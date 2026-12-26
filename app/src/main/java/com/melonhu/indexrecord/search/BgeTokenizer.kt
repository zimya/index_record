package com.melonhu.indexrecord.search

import java.text.Normalizer

/** Lowercase BertNormalizer + BertPreTokenizer + greedy WordPiece for bge-small-zh-v1.5. */
internal class BgeTokenizer(private val vocab: Map<String, Int>) {
    private val single = IntArray(65536) { UNK }.apply {
        vocab.forEach { (word, id) -> if (word.length == 1) this[word[0].code] = id }
    }
    private val maxPieceLength = vocab.keys.maxOf { it.length }
    private val instruction = tokens("为这个句子生成表示以用于检索相关文章：")

    fun query(text: String) = wrap(instruction, tokens(text.trim().take(300)))

    fun document(input: DocumentInput): IntArray {
        // Keep the complete body segment, shortening a long heading first.
        val body = tokens(input.text)
        val title = input.title.takeUnless { it.isBlank() || it == input.text }
        val prefix = if (title == null) IntArray(0) else tokens(title + "。")
        return wrap(prefix, body)
    }

    private fun wrap(prefix: IntArray, body: IntArray): IntArray {
        val n = minOf(body.size, MAX_TOKENS - 2)
        val p = minOf(prefix.size, MAX_TOKENS - 2 - n)
        return IntArray(p + n + 2).apply {
            this[0] = CLS
            prefix.copyInto(this, 1, 0, p)
            body.copyInto(this, p + 1, 0, n)
            this[lastIndex] = SEP
        }
    }

    internal fun tokens(text: String): IntArray {
        var ids = IntArray(text.length)
        var count = 0
        // NFD can expand one UTF-16 unit into multiple WordPieces.
        fun add(id: Int) {
            if (count == ids.size) ids = ids.copyOf(maxOf(8, count * 2))
            ids[count++] = id
        }
        val word = StringBuilder()
        fun finishWord() {
            if (word.isEmpty()) return
            val start = count
            val token = word.toString()
            word.setLength(0)
            if (token.codePointCount(0, token.length) > 100) {
                add(UNK)
                return
            }
            var pos = 0
            while (pos < token.length) {
                var end = minOf(token.length, pos + maxPieceLength)
                if (end < token.length && token[end].isLowSurrogate()) end--
                while (end > pos) {
                    val part = if (pos == 0) token.substring(0, end) else "##" + token.substring(pos, end)
                    val id = vocab[part]
                    if (id != null) {
                        add(id)
                        break
                    }
                    end -= Character.charCount(token.codePointBefore(end))
                }
                if (pos == end) {
                    count = start
                    add(UNK)
                    return
                }
                pos = end
            }
        }
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            when {
                cp in 0x4E00..0x9FFF || cp in 0x3400..0x4DBF || cp in 0xF900..0xFAFF ||
                    cp in 0x20000..0x2A6DF || cp in 0x2A700..0x2EBEF || cp in 0x2F800..0x2FA1F ||
                    isPunctuation(cp) || isVocabSymbol(cp) -> {
                    finishWord()
                    add(if (cp < single.size) single[cp] else vocab[String(Character.toChars(cp))] ?: UNK)
                }
                Character.isWhitespace(cp) || Character.isSpaceChar(cp) -> finishWord()
                cp == 0xFFFD || Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT.toInt() -> Unit
                cp in 'A'.code..'Z'.code -> word.append((cp + 32).toChar())
                cp < 128 -> word.append(cp.toChar())
                else -> appendNormalized(word, cp)
            }
        }
        finishWord()
        return if (count == ids.size) ids else ids.copyOf(count)
    }

    private fun appendNormalized(word: StringBuilder, cp: Int) {
        val lower = Character.toLowerCase(cp)
        val decomposed = Normalizer.normalize(String(Character.toChars(lower)), Normalizer.Form.NFD)
        var j = 0
        while (j < decomposed.length) {
            val part = decomposed.codePointAt(j)
            j += Character.charCount(part)
            if (Character.getType(part).toByte() != Character.NON_SPACING_MARK) {
                word.appendCodePoint(part)
            }
        }
    }

    private fun isVocabSymbol(cp: Int): Boolean {
        if (cp < 128 || cp >= single.size || single[cp] == UNK) return false
        return when (Character.getType(cp).toByte()) {
            Character.CURRENCY_SYMBOL, Character.MATH_SYMBOL, Character.OTHER_SYMBOL -> true
            else -> false
        }
    }

    private fun isPunctuation(cp: Int): Boolean = when (cp) {
        in 33..47, in 58..64, in 91..96, in 123..126 -> true
        else -> when (Character.getType(cp).toByte()) {
            Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION,
            Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION,
            Character.OTHER_PUNCTUATION -> true
            else -> false
        }
    }

    companion object {
        const val MAX_TOKENS = 512
        private const val UNK = 100
        private const val CLS = 101
        private const val SEP = 102

        fun read(reader: java.io.BufferedReader): BgeTokenizer {
            val words = HashMap<String, Int>(32768)
            var id = 0
            reader.forEachLine { words[it] = id++ }
            require(words["[CLS]"] == CLS && words["[SEP]"] == SEP && words["[UNK]"] == UNK)
            return BgeTokenizer(words)
        }
    }
}
