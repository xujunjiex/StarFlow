/*
 * Copyright 2016 Luca Martino.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copyFile of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

/*
 * Modified by murangogo in 2024
 * This file is derived from nie.translator.rtranslator project.
 * Modifications:
 * - Simplified the original implementation by removing unused features
 * - Retained only core translation functionality
 * Original source: https://github.com/niedev/RTranslator
 */

package translationapi.nllbtranslation;

import java.util.concurrent.atomic.AtomicLong;

public class SentencePieceProcessorJava implements AutoCloseable {
    //specialTokens is an array containing the symbols that sentencepiece does not translate correctly (their index is equal to their ID)
    private final String[] specialTokens = {"<s>", "<pad>", "</s>", "<unk>"};

    //Used to load SentencePieceProcessorInterface.cpp on application startup
    static {
        System.loadLibrary("sentencepiece");
    }

    private final AtomicLong spProcessorPointer = new AtomicLong();

    public SentencePieceProcessorJava(){
        spProcessorPointer.set(SentencePieceProcessorNative());
    }

    private long requirePointer() {
        long ptr = spProcessorPointer.get();
        if (ptr == 0L) {
            throw new IllegalStateException("SentencePieceProcessor is already closed");
        }
        return ptr;
    }

    public synchronized void Load(String vocab_file){
        LoadNative(requirePointer(),vocab_file);
    }
    public synchronized int[] encode(String text){
        return encodeNative(requirePointer(),text);
    }
    public synchronized int PieceToID(String token){
        for (int i=0; i < specialTokens.length; i++){
            if(token.equals(specialTokens[i])){
                return i;
            }
        }
        return PieceToIDNative(requirePointer(),token)+1;
    }

    public synchronized String IDToPiece(int id){
        return IDToPieceNative(requirePointer(),id);
    }

    @Override
    public synchronized void close() {
        long ptr = spProcessorPointer.getAndSet(0L);
        if (ptr != 0L) {
            DestroyNative(ptr);
        }
    }

    //this method not work (we convert one token at a time using IdToPiece to do the decode)
    /*public String decode(int[] ids){
        String text = decodeNative(spProcessorPointer,ids);
        if(text.charAt(0) == '_'){
            text = text.substring(1);
        }
        return text.replace('_', ' ');
    }*/

    private native long SentencePieceProcessorNative();
    private native void DestroyNative(long processor);
    private native void LoadNative(long processor, String vocab_file);
    private native int[] encodeNative(long processor, String text);
    private native int PieceToIDNative(long processor, String token);
    public native String IDToPieceNative(long processor, int id);
    private native String decodeNative(long processor, int[] ids);
}
