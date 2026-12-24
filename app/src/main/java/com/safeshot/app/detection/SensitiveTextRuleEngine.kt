package com.safeshot.app.detection

import android.graphics.RectF
import com.google.mlkit.vision.text.Text
import com.safeshot.app.model.RedactionItem
import com.safeshot.app.model.RedactionSource
import kotlin.math.max
import kotlin.math.min

/**
 * Offline regex & heuristic redaction engine for Chinese + English mobile screenshots.
 * Maps matched character spans onto ML Kit symbol/element bounding boxes so only the sensitive
 * value (not surrounding label text) is redacted.
 */
object SensitiveTextRuleEngine {

    const val CUSTOM_KEYWORD_LABEL = "Custom Keyword"

    private data class RuleSpec(
        val label: String,
        val regex: Regex,
        val groupIndex: Int = 0,
        val validator: ((String) -> Boolean)? = null
    )

    private val RULES: List<RuleSpec> = listOf(
        // China Mainland 11-digit mobile numbers (plain or spaced/hyphenated)
        RuleSpec(
            label = "Phone Number",
            regex = Regex("""(?<!\d)(?:\+?86[\s-]?)?1[3-9]\d[\s-]?\d{4}[\s-]?\d{4}(?!\d)""")
        ),
        // Masked mobile numbers (e.g. 138****5920)
        RuleSpec(
            label = "Phone Number",
            regex = Regex("""(?<!\d)1[3-9]\d\*{3,5}\d{3,4}(?!\d)""")
        ),
        // China landline (e.g. 010-88886666, 0755-23456789)
        RuleSpec(
            label = "Phone Number",
            regex = Regex("""(?<!\d)0\d{2,3}-\d{7,8}(?!\d)""")
        ),
        // China 18-digit Resident ID Card (strict ISO 7064 MOD 11-2 checksum)
        RuleSpec(
            label = "ID Card",
            regex = Regex("""(?<!\d)[1-9]\d{5}(?:19|20)\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])\d{3}[\dXx](?!\d)"""),
            validator = ::isValidChinaIdCard
        ),
        // Masked ID / sensitive numeric tail (e.g. 4101**********482X)
        RuleSpec(
            label = "ID Card",
            regex = Regex("""(?<!\d)\d{3,6}\*{4,12}[\dXx]{2,4}(?!\d)""")
        ),
        // Bank card number (16-19 digits, optional spaces/hyphens, strict Luhn check)
        RuleSpec(
            label = "Bank Card",
            regex = Regex("""(?<!\d)(?:\d[\s-]?){15,18}\d(?!\d)"""),
            validator = ::isValidBankCard
        ),
        // Email address
        RuleSpec(
            label = "Email",
            regex = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
        ),
        // IPv4 address
        RuleSpec(
            label = "IP Address",
            regex = Regex("""(?<!\d)(?:(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.){3}(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(?!\d)""")
        ),
        // China vehicle license plate (standard 7-char & new-energy 8-char)
        RuleSpec(
            label = "License Plate",
            regex = Regex("""[京津沪渝冀豫云辽黑湘皖鲁新苏浙赣鄂桂甘晋蒙陕吉闽贵粤青藏川宁琼使领][A-Z][·•\s-]?[A-HJ-NP-Z0-9]{5,6}""")
        ),
        // Explicitly labeled account / ID / tracking / card values -> redact value group only
        RuleSpec(
            label = "Account ID",
            regex = Regex(
                """(?:微信号?|WeChat|WX|QQ号?|账号|账户|收款卡号|收款账号|银行卡号?|卡号|证件号|证件尾号|护照号?|税号|纳税人识别号|订单号|快递单号|运单号)[\s:：]+([A-Za-z0-9_\-*·\s]{5,28})""",
                RegexOption.IGNORE_CASE
            ),
            groupIndex = 1,
            validator = { value -> value.any { it.isDigit() || it.isLetter() } }
        ),
        // Chinese street / residential address (explicit label -> value group)
        RuleSpec(
            label = "Street Address",
            regex = Regex("""(?:收件地址|收货地址|联系地址|家庭住址|居住地址|详细地址|地址)[\s:：]+([^
]{6,40})"""),
            groupIndex = 1
        ),
        // Standalone Chinese street / building / unit / room address
        RuleSpec(
            label = "Street Address",
            regex = Regex("""(?:[一-龥]{2,6}(?:省|市|区|县|镇|街道))?[一-龥A-Za-z0-9]{2,14}(?:路|街|大道|巷|弄|胡同|小区|花园|大厦|广场|号院|号楼|栋|幢|单元|室)[一-龥A-Za-z0-9\-]{0,16}"""),
            validator = { value ->
                value.length >= 6 &&
                    (value.any { it.isDigit() } || value.contains("区") || value.contains("市") || value.contains("小区"))
            }
        )
    )

    fun extractFromOcr(
        ocrText: Text,
        imageWidth: Int,
        imageHeight: Int,
        customKeywords: List<String> = emptyList()
    ): List<RedactionItem> {
        if (imageWidth <= 0 || imageHeight <= 0) return emptyList()

        // Ignore false positives inside the narrow top status bar strip (clock, signal, battery)
        val statusBarCutoffY = imageHeight * 0.036f

        val normalizedKeywords = customKeywords
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
            .sortedByDescending { it.length }
            .toList()

        val results = mutableListOf<RedactionItem>()
        var seq = 1

        for (block in ocrText.textBlocks) {
            for (line in block.lines) {
                val lineBox = line.boundingBox ?: continue
                if (lineBox.bottom <= statusBarCutoffY) continue

                val lineText = line.text
                if (lineText.isEmpty()) continue

                // Highest priority: user-defined always-hide keywords (runs on short lines too)
                for (keyword in normalizedKeywords) {
                    var searchFrom = 0
                    while (searchFrom <= lineText.length - keyword.length) {
                        val matchStart = lineText.indexOf(keyword, startIndex = searchFrom, ignoreCase = true)
                        if (matchStart < 0) break
                        val matchEnd = matchStart + keyword.length - 1
                        val rect = resolveSubRangeRect(
                            line = line,
                            startIdx = matchStart,
                            endIdx = matchEnd,
                            imageWidth = imageWidth,
                            imageHeight = imageHeight
                        )
                        if (rect != null) {
                            results.add(
                                RedactionItem(
                                    id = "auto_ocr_${seq++}",
                                    bounds = rect,
                                    label = CUSTOM_KEYWORD_LABEL,
                                    source = RedactionSource.AUTO_REGEX,
                                    isEnabled = true
                                )
                            )
                        }
                        searchFrom = matchEnd + 1
                    }
                }

                if (lineText.length < 5) continue

                for (rule in RULES) {
                    for (match in rule.regex.findAll(lineText)) {
                        val group = match.groups[rule.groupIndex] ?: continue
                        val rawValue = group.value.trim()
                        if (rawValue.isEmpty()) continue
                        if (rule.validator != null && !rule.validator.invoke(rawValue)) continue

                        val trimStartOffset = group.value.indexOf(rawValue).coerceAtLeast(0)
                        val startIdx = group.range.first + trimStartOffset
                        val endIdx = startIdx + rawValue.length - 1

                        val rect = resolveSubRangeRect(
                            line = line,
                            startIdx = startIdx,
                            endIdx = endIdx,
                            imageWidth = imageWidth,
                            imageHeight = imageHeight
                        ) ?: continue

                        results.add(
                            RedactionItem(
                                id = "auto_ocr_${seq++}",
                                bounds = rect,
                                label = rule.label,
                                source = RedactionSource.AUTO_REGEX,
                                isEnabled = true
                            )
                        )
                    }
                }
            }
        }

        return results
    }

    /**
     * Maps a character range [startIdx..endIdx] in line.text to the raw glyph bounding box
     * using ML Kit's symbol/element boxes (with line-height vertical normalization and
     * proportional horizontal fallback). Padding and vertical gap separation are applied
     * centrally after OCR deduplication.
     */
    internal fun resolveSubRangeRect(
        line: Text.Line,
        startIdx: Int,
        endIdx: Int,
        imageWidth: Int,
        imageHeight: Int,
        padX: Float = 0f,
        padY: Float = 0f
    ): RectF? {
        val lineText = line.text
        val lineBox = line.boundingBox ?: return null
        if (lineText.isEmpty() || startIdx < 0 || endIdx >= lineText.length || startIdx > endIdx) {
            return null
        }

        var unionLeft = Float.POSITIVE_INFINITY
        var unionTop = Float.POSITIVE_INFINITY
        var unionRight = Float.NEGATIVE_INFINITY
        var unionBottom = Float.NEGATIVE_INFINITY

        var cursor = 0
        for (element in line.elements) {
            val elemText = element.text
            if (elemText.isEmpty()) continue

            val elemStart = lineText.indexOf(elemText, startIndex = cursor)
            if (elemStart < 0) continue
            val elemEnd = elemStart + elemText.length - 1
            cursor = elemEnd + 1

            if (elemEnd < startIdx || elemStart > endIdx) continue

            val symbols = element.symbols
            if (symbols.isNotEmpty() && symbols.size == elemText.length) {
                for (i in symbols.indices) {
                    val charIdx = elemStart + i
                    if (charIdx in startIdx..endIdx) {
                        val sBox = symbols[i].boundingBox ?: continue
                        unionLeft = min(unionLeft, sBox.left.toFloat())
                        unionTop = min(unionTop, sBox.top.toFloat())
                        unionRight = max(unionRight, sBox.right.toFloat())
                        unionBottom = max(unionBottom, sBox.bottom.toFloat())
                    }
                }
            } else {
                val eBox = element.boundingBox ?: continue
                val overlapStart = max(startIdx, elemStart)
                val overlapEnd = min(endIdx, elemEnd)
                val fracStart = (overlapStart - elemStart).toFloat() / elemText.length.toFloat()
                val fracEnd = (overlapEnd - elemStart + 1).toFloat() / elemText.length.toFloat()
                val left = eBox.left + eBox.width() * fracStart
                val right = eBox.left + eBox.width() * fracEnd
                unionLeft = min(unionLeft, left)
                unionTop = min(unionTop, eBox.top.toFloat())
                unionRight = max(unionRight, right)
                unionBottom = max(unionBottom, eBox.bottom.toFloat())
            }
        }

        if (!unionLeft.isFinite() || !unionRight.isFinite() || unionRight <= unionLeft) {
            val fracStart = startIdx.toFloat() / lineText.length.toFloat()
            val fracEnd = (endIdx + 1).toFloat() / lineText.length.toFloat()
            unionLeft = lineBox.left + lineBox.width() * fracStart
            unionRight = lineBox.left + lineBox.width() * fracEnd
            unionTop = lineBox.top.toFloat()
            unionBottom = lineBox.bottom.toFloat()
        } else {
            // Align vertical bounds to line.boundingBox so numeric/Latin spans match CJK line height,
            // while guarding against skewed/abnormal line boxes.
            val symHeight = unionBottom - unionTop
            if (symHeight > 0f && lineBox.height().toFloat() <= symHeight * 1.45f) {
                unionTop = min(unionTop, lineBox.top.toFloat())
                unionBottom = max(unionBottom, lineBox.bottom.toFloat())
            }
        }

        return RectF(
            (unionLeft - padX).coerceIn(0f, imageWidth.toFloat()),
            (unionTop - padY).coerceIn(0f, imageHeight.toFloat()),
            (unionRight + padX).coerceIn(0f, imageWidth.toFloat()),
            (unionBottom + padY).coerceIn(0f, imageHeight.toFloat())
        ).takeIf { it.width() >= 8f && it.height() >= 8f }
    }

    private fun isValidChinaIdCard(raw: String): Boolean {
        val id = raw.uppercase()
        if (id.length != 18) return false
        val weights = intArrayOf(7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2)
        val checkChars = charArrayOf('1', '0', 'X', '9', '8', '7', '6', '5', '4', '3', '2')
        var sum = 0
        for (i in 0 until 17) {
            val digit = id[i] - '0'
            if (digit !in 0..9) return false
            sum += digit * weights[i]
        }
        return checkChars[sum % 11] == id[17]
    }

    private fun isValidBankCard(raw: String): Boolean {
        val digits = raw.filter { it.isDigit() }
        if (digits.length !in 16..19) return false
        // Reject obvious repeated digits like 0000000000000000
        if (digits.all { it == digits[0] }) return false

        var sum = 0
        var doubleNext = false
        for (i in digits.length - 1 downTo 0) {
            var d = digits[i] - '0'
            if (doubleNext) {
                d *= 2
                if (d > 9) d -= 9
            }
            sum += d
            doubleNext = !doubleNext
        }
        return sum % 10 == 0
    }
}
