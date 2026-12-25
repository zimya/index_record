package com.melonhu.indexrecord.search

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FastTextEncoderTest {
    private val tokenizer by lazy {
        BgeTokenizer.read(File("src/main/assets/bge/vocab.txt").bufferedReader())
    }

    @Test
    fun usesPackagedVocabForChineseLowercaseWordPiecesAccentsAndSymbols() {
        assertArrayEquals(
            intArrayOf(2769, 4263, 8254, 8118, 117, 8254, 2797, 3322, 8013),
            tokenizer.tokens("我爱androids, Android\t手机！")
        )
        assertArrayEquals(tokenizer.tokens("iphone python ai coffee"), tokenizer.tokens("iPhone Python AI Coffee"))
        assertArrayEquals(tokenizer.tokens("cafe resume"), tokenizer.tokens("café résumé"))
        assertArrayEquals(tokenizer.tokens("￥ 50 100 € a → b"), tokenizer.tokens("￥50 100€ A→B"))
        assertArrayEquals(intArrayOf(8701, 8572), tokenizer.tokens("he\u0000llo\nworld"))
        // A missing suffix invalidates the whole word, including any previously matched prefix.
        assertArrayEquals(intArrayOf(100, 100, 4344), tokenizer.tokens("hello🦊 " + "a".repeat(101) + "猫"))
    }

    @Test
    fun documentsKeepBodyBeforeTruncatingTheTitleAndQueriesAloneHaveInstructions() {
        assertArrayEquals(intArrayOf(101, 7434, 511, 2255, 102), tokenizer.document(DocumentInput("雪", "山")))
        assertArrayEquals(intArrayOf(101, 7434, 102), tokenizer.document(DocumentInput("雪", "雪")))
        val full = tokenizer.document(DocumentInput("雪".repeat(120), "山".repeat(500)))
        assertEquals(512, full.size)
        assertEquals(500, full.count { it == 2255 })
        assertEquals(10, full.count { it == 7434 })
        assertEquals(101, full.first())
        assertEquals(102, full.last())
        val instruction = tokenizer.tokens("为这个句子生成表示以用于检索相关文章：")
        assertArrayEquals(intArrayOf(101) + instruction + intArrayOf(7434, 102), tokenizer.query(" 雪 "))
        assertEquals(300, tokenizer.query("山".repeat(600)).count { it == 2255 })
    }

    @Test
    fun batchesBoundThePaddedTensorAndPreserveOriginalInputIndices() {
        val sizes = listOf(12, 500, 120, 12, 512, 110, 121, 130, 26, 17) + List(23) { 10 }
        val groups = bgeBatches(sizes.map { IntArray(it) })
        assertEquals(sizes.indices.sortedByDescending { sizes[it] }, groups.flatten())
        assertTrue(groups.any { it.size == 8 })
        for (group in groups) {
            assertTrue(group.size in 1..8)
            val longest = group.maxOf { sizes[it] }
            assertTrue(longest * group.size <= BgeTokenizer.MAX_TOKENS)
            assertTrue(longest <= group.minOf { sizes[it] } * 3 / 2)
        }
        assertTrue(bgeBatches(emptyList()).isEmpty())
    }
}
