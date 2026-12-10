package com.localinterpreter.tablet.llm

import org.junit.Assert.assertEquals
import org.junit.Test

/** 与 Rust 核心 core/crates/core-llama/src/prompts.rs 的测试用例一致，保证两边提示词逐字相同。 */
class HyMt2PromptTest {
    @Test
    fun chineseDefaultTemplate() {
        assertEquals(
            "将以下文本翻译为英语，注意只需要输出翻译后的结果，不要额外解释：\n\n今天天气真好。",
            HyMt2Prompt.translation("今天天气真好。", "zh", "en"),
        )
        assertEquals(
            "将以下文本翻译为中文，注意只需要输出翻译后的结果，不要额外解释：\n\nHello.",
            HyMt2Prompt.translation(" Hello. ", "en", "zh"),
        )
    }

    @Test
    fun englishTemplateForNonChinesePairs() {
        assertEquals(
            "Translate the following text into English. Note that you should only output the translated result without any additional explanation:\n\nBonjour",
            HyMt2Prompt.translation("Bonjour", "fr", "en-US"),
        )
    }

    @Test
    fun terminologyVariantSkipsBlankAndDuplicateTerms() {
        val terms = listOf(
            "梯度下降" to "gradient descent",
            "梯度下降" to "GD",
            " " to "x",
            "损失函数" to "loss function",
        )
        assertEquals(
            "参考下面的翻译：\n梯度下降 翻译成 gradient descent\n损失函数 翻译成 loss function\n将以下文本翻译为英语，注意只需要输出翻译后的结果，不要额外解释：\n\n用梯度下降最小化损失函数",
            HyMt2Prompt.translation("用梯度下降最小化损失函数", "zh", "en", terms),
        )
    }

    @Test
    fun englishTerminologyVariant() {
        assertEquals(
            "Reference the following translations:\nBonjour translates to Hello\n\nTranslate the following text into English. Note that you must ONLY output the translated result without any additional explanation:\n\nBonjour Paris",
            HyMt2Prompt.translation("Bonjour Paris", "fr", "en", listOf("Bonjour" to "Hello")),
        )
    }

    @Test
    fun backgroundTemplate() {
        assertEquals(
            "【背景信息】\nSo the price goes up\n\n请结合背景信息将以下文本翻译为中文。\n\n【待翻译文本】\nand the quantity falls",
            HyMt2Prompt.translationWithBackground(" and the quantity falls ", "en", "zh", " So the price goes up "),
        )
        assertEquals(
            "[Background Information]\nBonjour\n\nPlease translate the following text into German, " +
                "taking the provided background information into consideration.\n\n[Source Text]\nmerci",
            HyMt2Prompt.translationWithBackground("merci", "fr", "de", "Bonjour"),
        )
        assertEquals(
            "参考下面的翻译：\nprice ceiling 翻译成 价格上限\n\n【背景信息】\nA\n\n请结合背景信息将以下文本翻译为中文。\n\n【待翻译文本】\nB",
            HyMt2Prompt.translationWithBackground("B", "en", "zh", "A", listOf("price ceiling" to "价格上限")),
        )
    }

    @Test
    fun languageNames() {
        assertEquals("繁体中文", HyMt2Prompt.languageZh("zh-TW"))
        assertEquals("日语", HyMt2Prompt.languageZh("ja"))
        assertEquals("Portuguese", HyMt2Prompt.languageEn("pt_BR"))
        assertEquals("English", HyMt2Prompt.languageEn("xx"))
    }

    @Test
    fun glossaryTermsOnlyWhenTheyAppear() {
        val glossary = "gradient descent→梯度下降；loss function→损失函数；overfitting→过拟合"
        assertEquals(
            listOf("gradient descent" to "梯度下降"),
            HyMt2Prompt.termsFor("Gradient descent keeps going downhill.", glossary),
        )
        // 反方向（原文里出现的是译名）时把这一对倒过来。
        assertEquals(
            listOf("损失函数" to "loss function"),
            HyMt2Prompt.termsFor("这个损失函数是凸的。", glossary),
        )
        assertEquals(emptyList<Pair<String, String>>(), HyMt2Prompt.termsFor("Okay, let's take a break.", glossary))
    }
}
