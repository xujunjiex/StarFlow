/*
 * Copyright (C) 2024 murangogo
 *
 * This library is free software; you can redistribute it and/or modify it under
 * the terms of the GNU Lesser General Public License as published by the Free
 * Software Foundation; either version 3 of the License, or (at your option)
 * any later version.
 *
 * This library is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License along
 * with this library; if not, write to the Free Software Foundation, Inc.,
 * 59 Temple Place, Suite 330, Boston, MA 02111-1307 USA
 */

package com.moe.starflow.me
import com.moe.starflow.translate.widget.*
import com.moe.starflow.translate.autotranslate.*
import com.moe.starflow.translate.screenshot.*

import android.annotation.SuppressLint
import android.content.pm.ActivityInfo
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.moe.starflow.BaseActivity
import com.moe.starflow.databinding.ActivityManageBinding
import com.moe.starflow.download.ModelKey
import com.moe.starflow.me.about.OpenSource
import com.moe.starflow.me.model.CcTableModelFragment
import com.moe.starflow.me.model.NllbModelFragment
import com.moe.starflow.me.model.LlamaCppModelFragment
import com.moe.starflow.me.apiconfig.OnlineAPI
import com.moe.starflow.me.apiconfig.OpenAIText
import com.moe.starflow.me.apiconfig.CustomTextAPI
import com.moe.starflow.me.apiconfig.CustomPicAPI

class ManageActivity : BaseActivity() {

    companion object {
        const val EXTRA_FRAGMENT_TYPE = "fragment_type"
        const val EXTRA_CUSTOM_CODE = "custom_code"
        const val EXTRA_IS_NEW = "is_new"
        const val TYPE_FRAGMENT_MANAGE_NLLB = 2
        /** 兼容旧入口（值 12 保留）：现在指向 LlamaCpp 模型管理页 */
        const val TYPE_FRAGMENT_MANAGE_HYMT2 = 12
        /** LlamaCpp 模型管理页（内置 Hy-MT2 + 导入的 GGUF） */
        const val TYPE_FRAGMENT_MANAGE_LLAMACPP = 13
        /** 简繁转换表（离线词典）管理页 */
        const val TYPE_FRAGMENT_MANAGE_CC_TABLE = 14
        // 1 已废弃：原 ML Kit 离线翻译（已移除）
        const val TYPE_FRAGMENT_MANAGE_NIU_API = 3
        const val TYPE_FRAGMENT_MANAGE_VOLC_API = 4
        const val TYPE_FRAGMENT_MANAGE_AZURE_API = 5
        const val TYPE_FRAGMENT_MANAGE_BAIDU_API = 6
        const val TYPE_FRAGMENT_MANAGE_TENCENT_API = 7
        const val TYPE_FRAGMENT_MANAGE_CUSTOM_TEXT_API = 8
        const val TYPE_FRAGMENT_MANAGE_CUSTOM_PIC_API = 9
        const val TYPE_FRAGMENT_MANAGE_OPENAI_API = 10
        const val TYPE_FRAGMENT_MANAGE_DEEPL_API = 11
        const val CODE_CUSTOM_0 = 0
        const val CODE_CUSTOM_1 = 1
        const val CODE_CUSTOM_2 = 2
        const val OPEN_SOURCE = 99
    }

    private lateinit var binding: ActivityManageBinding
    @SuppressLint("CommitTransaction")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT) //锁定竖屏
        binding = ActivityManageBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarsPadding(binding.manageFragmentContainer, true, true)

        when(intent.getIntExtra(EXTRA_FRAGMENT_TYPE,0)){
            // TYPE_FRAGMENT_MANAGE_MLKIT (1) 已废弃：ML Kit 离线翻译已移除
            TYPE_FRAGMENT_MANAGE_NLLB-> {
                val fragment = NllbModelFragment.newInstance(ModelKey.NLLB_GROUP)
                supportFragmentManager.beginTransaction()
                    .replace(binding.manageFragmentContainer.id, fragment)
                    .commit()
            }
            TYPE_FRAGMENT_MANAGE_HYMT2, TYPE_FRAGMENT_MANAGE_LLAMACPP -> {
                val fragment = LlamaCppModelFragment()
                supportFragmentManager.beginTransaction()
                    .replace(binding.manageFragmentContainer.id, fragment)
                    .commit()
            }
            TYPE_FRAGMENT_MANAGE_CC_TABLE -> {
                supportFragmentManager.beginTransaction()
                    .replace(binding.manageFragmentContainer.id, CcTableModelFragment())
                    .commit()
            }
            TYPE_FRAGMENT_MANAGE_NIU_API->{
                val fragment = OnlineAPI()
                val args = Bundle().apply {
                    putString("api_type", "niu")
                }
                fragment.arguments = args
                supportFragmentManager.beginTransaction()
                    .replace(binding.manageFragmentContainer.id, fragment)
                    .commit()
            }
            TYPE_FRAGMENT_MANAGE_OPENAI_API->{
                val fragment = OpenAIText()
                val args = Bundle().apply {
                    putInt(EXTRA_CUSTOM_CODE, intent.getIntExtra(EXTRA_CUSTOM_CODE, 0))
                    putBoolean(EXTRA_IS_NEW, intent.getBooleanExtra(EXTRA_IS_NEW, false))
                }
                fragment.arguments = args
                supportFragmentManager.beginTransaction()
                    .replace(binding.manageFragmentContainer.id, fragment)
                    .commit()
            }
            TYPE_FRAGMENT_MANAGE_VOLC_API->{
                val fragment = OnlineAPI()
                val args = Bundle().apply {
                    putString("api_type", "volc")
                }
                fragment.arguments = args
                supportFragmentManager.beginTransaction()
                    .replace(binding.manageFragmentContainer.id, fragment)
                    .commit()
            }
            TYPE_FRAGMENT_MANAGE_AZURE_API->{
                val fragment = OnlineAPI()
                val args = Bundle().apply {
                    putString("api_type", "azure")
                }
                fragment.arguments = args
                supportFragmentManager.beginTransaction()
                    .replace(binding.manageFragmentContainer.id, fragment)
                    .commit()
            }
            TYPE_FRAGMENT_MANAGE_DEEPL_API->{
                val fragment = OnlineAPI()
                val args = Bundle().apply {
                    putString("api_type", "deepl")
                }
                fragment.arguments = args
                supportFragmentManager.beginTransaction()
                    .replace(binding.manageFragmentContainer.id, fragment)
                    .commit()
            }
            TYPE_FRAGMENT_MANAGE_BAIDU_API->{
                val fragment = OnlineAPI()
                val args = Bundle().apply {
                    putString("api_type", "baidu")
                }
                fragment.arguments = args
                supportFragmentManager.beginTransaction()
                    .replace(binding.manageFragmentContainer.id, fragment)
                    .commit()
            }
            TYPE_FRAGMENT_MANAGE_TENCENT_API->{
                val fragment = OnlineAPI()
                val args = Bundle().apply {
                    putString("api_type", "tencent")
                }
                fragment.arguments = args
                supportFragmentManager.beginTransaction()
                    .replace(binding.manageFragmentContainer.id, fragment)
                    .commit()
            }
            TYPE_FRAGMENT_MANAGE_CUSTOM_TEXT_API->{
                val fragment = CustomTextAPI()
                val args = Bundle().apply {
                    putInt(EXTRA_CUSTOM_CODE, intent.getIntExtra(EXTRA_CUSTOM_CODE,0))
                    putBoolean(EXTRA_IS_NEW, intent.getBooleanExtra(EXTRA_IS_NEW, false))
                }
                fragment.arguments = args
                supportFragmentManager.beginTransaction()
                    .replace(binding.manageFragmentContainer.id, fragment)
                    .commit()
            }
            TYPE_FRAGMENT_MANAGE_CUSTOM_PIC_API->{
                val fragment = CustomPicAPI()
                val args = Bundle().apply {
                    putInt(EXTRA_CUSTOM_CODE, intent.getIntExtra(EXTRA_CUSTOM_CODE,0))
                    putBoolean(EXTRA_IS_NEW, intent.getBooleanExtra(EXTRA_IS_NEW, false))
                }
                fragment.arguments = args
                supportFragmentManager.beginTransaction()
                    .replace(binding.manageFragmentContainer.id, fragment)
                    .commit()
            }
            OPEN_SOURCE-> {
                val fragment = OpenSource()
                supportFragmentManager.beginTransaction()
                    .replace(binding.manageFragmentContainer.id, fragment)
                    .commit()
            }
            else-> Toast.makeText(applicationContext,"Unknown Error.", Toast.LENGTH_LONG).show()
        }
    }
}