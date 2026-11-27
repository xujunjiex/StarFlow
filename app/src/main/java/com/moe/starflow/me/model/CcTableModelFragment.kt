package com.moe.starflow.me.model

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.moe.starflow.R
import com.moe.starflow.databinding.FragmentCcTableModelBinding
import com.moe.starflow.download.DownloadState
import com.moe.starflow.download.ModelDownloadRepository
import com.moe.starflow.download.ModelDownloadService
import com.moe.starflow.download.ModelKey
import com.moe.starflow.translate.cc.CcPack
import com.moe.starflow.translate.cc.ChineseScriptConverter
import com.moe.starflow.utils.CustomPreference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 简繁转换表（离线词典）管理页。
 *
 * 与 [LlamaCppModelFragment] 采用相同的卡片容器与胶囊按钮主题：
 * - [ModelDownloadRepository]（`ModelKey.ZH_SCRIPT_CC_GROUP`）为下载真值；
 * - 刚从非就绪跃迁到 [DownloadState.Done] 时在后台预热词典并自动开启总开关；
 * - 删除词典后若不再可用，同步关闭总开关（用户下次重新下载会再打开）。
 */
class CcTableModelFragment : Fragment() {

    private companion object {
        val CC_KEY = ModelKey.ZH_SCRIPT_CC_GROUP
    }

    private var _binding: FragmentCcTableModelBinding? = null
    private val binding get() = _binding!!

    private lateinit var repo: ModelDownloadRepository

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentCcTableModelBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ctx = requireContext()
        val appContext = ctx.applicationContext
        repo = ModelDownloadRepository.getInstance(ctx)

        binding.ccMeta.text = getString(
            R.string.cc_meta_info,
            Formatter.formatShortFileSize(ctx, CcPack.TOTAL_BYTES),
        )
        binding.btnSourceLink.setOnClickListener {
            val url = repo.getBrowserUrl(CC_KEY) ?: return@setOnClickListener
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        }
        binding.btnDownload.setOnClickListener {
            ModelDownloadService.startDownload(requireContext(), CC_KEY, isResume = false)
        }
        binding.btnResume.setOnClickListener {
            ModelDownloadService.startDownload(requireContext(), CC_KEY, isResume = true)
        }
        binding.btnPause.setOnClickListener {
            ModelDownloadService.pauseDownload(requireContext(), CC_KEY)
        }
        binding.btnCancel.setOnClickListener {
            ModelDownloadService.cancelDownload(requireContext(), CC_KEY)
        }
        binding.btnDelete.setOnClickListener {
            confirmDelete()
        }

        render(repo.getState(CC_KEY))
        viewLifecycleOwner.lifecycleScope.launch {
            repo.refreshFromDisk(CC_KEY)
            var seenInitial = false
            var wasDone = false
            repo.observe().collect { snapshot ->
                val state = snapshot.states[CC_KEY] ?: DownloadState.Idle
                render(state)
                if (!seenInitial) {
                    seenInitial = true
                    wasDone = state is DownloadState.Done
                    if (wasDone) {
                        launch(Dispatchers.IO) { ChineseScriptConverter.warmUp(appContext) }
                    }
                } else if (state is DownloadState.Done && !wasDone) {
                    wasDone = true
                    CustomPreference.getInstance(appContext)
                        .getSharedPreferences()
                        .edit()
                        .putBoolean(CcPack.KEY_ENABLED, true)
                        .apply()
                    launch(Dispatchers.IO) { ChineseScriptConverter.warmUp(appContext) }
                } else if (state !is DownloadState.Done && wasDone) {
                    wasDone = false
                }
            }
        }
    }

    private fun confirmDelete() {
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.cc_pack_name)
            .setMessage(R.string.cc_delete_confirm_message)
            .setPositiveButton(R.string.delete) { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    val appContext = requireContext().applicationContext
                    repo.deleteDownload(CC_KEY)
                    repo.refreshFromDisk(CC_KEY)
                    if (!CcPack.isAvailable(appContext)) {
                        CustomPreference.getInstance(appContext)
                            .getSharedPreferences()
                            .edit()
                            .putBoolean(CcPack.KEY_ENABLED, false)
                            .apply()
                    }
                }
            }
            .setNegativeButton(R.string.user_cancel, null)
            .create()
            .also { it.window?.setBackgroundDrawableResource(R.drawable.dialog_background) }
            .show()
    }

    private fun render(state: DownloadState) {
        val b = _binding ?: return
        val ctx = context ?: return
        fun size(bytes: Long): String = Formatter.formatShortFileSize(ctx, bytes)

        // 每个状态显式赋值 5 个按钮与角标/进度条的可见性，避免上一轮状态残留
        b.ccBadge.visibility = View.GONE
        b.ccProgress.visibility = View.GONE
        b.btnDownload.visibility = View.GONE
        b.btnResume.visibility = View.GONE
        b.btnPause.visibility = View.GONE
        b.btnCancel.visibility = View.GONE
        b.btnDelete.visibility = View.GONE

        when (state) {
            is DownloadState.Done -> {
                b.ccBadge.visibility = View.VISIBLE
                b.btnDelete.visibility = View.VISIBLE
                b.ccStatus.text = getString(R.string.cc_state_ready, size(CcPack.TOTAL_BYTES))
            }
            is DownloadState.Running -> {
                val percent = if (state.totalBytes > 0) {
                    (state.bytesDownloaded * 100 / state.totalBytes).toInt().coerceIn(0, 100)
                } else 0
                b.ccProgress.visibility = View.VISIBLE
                b.ccProgress.progress = percent
                b.btnPause.visibility = View.VISIBLE
                b.btnCancel.visibility = View.VISIBLE
                b.ccStatus.text = getString(
                    R.string.cc_state_downloading,
                    percent,
                    state.currentFileIndex + 1,
                    state.currentFileCount,
                )
            }
            is DownloadState.Paused -> {
                val percent = if (state.totalBytes > 0) {
                    (state.bytesDownloaded * 100 / state.totalBytes).toInt().coerceIn(0, 100)
                } else 0
                b.ccProgress.visibility = View.VISIBLE
                b.ccProgress.progress = percent
                b.btnResume.visibility = View.VISIBLE
                b.btnCancel.visibility = View.VISIBLE
                b.ccStatus.text = getString(
                    R.string.cc_state_paused,
                    size(state.bytesDownloaded),
                    size(state.totalBytes),
                )
            }
            is DownloadState.Partial -> {
                val percent = if (state.totalBytes > 0) {
                    (state.bytesDownloaded * 100 / state.totalBytes).toInt().coerceIn(0, 100)
                } else 0
                b.ccProgress.visibility = View.VISIBLE
                b.ccProgress.progress = percent
                b.btnResume.visibility = View.VISIBLE
                b.btnCancel.visibility = View.VISIBLE
                b.ccStatus.text = getString(
                    R.string.cc_state_paused,
                    size(state.bytesDownloaded),
                    size(state.totalBytes),
                )
            }
            else -> {
                b.btnDownload.visibility = View.VISIBLE
                b.ccStatus.text = getString(
                    R.string.cc_state_not_downloaded,
                    size(CcPack.TOTAL_BYTES),
                )
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
