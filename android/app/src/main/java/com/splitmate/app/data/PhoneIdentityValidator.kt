package com.splitmate.app.data

object PhoneIdentityValidator {
    fun normalizeIndianPhone10(raw: String): String {
        val digits = raw.filter { it.isDigit() }
        return when {
            digits.length == 12 && digits.startsWith("91") -> digits.drop(2)
            digits.length == 11 && digits.startsWith("0") -> digits.drop(1)
            digits.length == 10 -> digits
            digits.length > 10 -> digits.takeLast(10)
            else -> ""
        }
    }

    fun isValidIndianMobile10(phone10: String): Boolean {
        return phone10.length == 10 && phone10[0] in '6'..'9' && phone10.all { it.isDigit() }
    }

    fun normalizeIndianMobile(raw: String): String {
        val p10 = normalizeIndianPhone10(raw)
        return if (isValidIndianMobile10(p10)) p10 else ""
    }

    fun normalizeTo10DigitIndianMobile(raw: String): String = normalizeIndianMobile(raw)

    fun isValidIndianMobile(raw: String): Boolean = isValidIndianMobile10(normalizeIndianPhone10(raw))

    /**
     * Extracts a valid 10-digit Indian phone number from either `userPhone` or a phone-based `upiId`
     * (e.g. `"9876543210@upi"`, `"9876543210@ybl"`, `"9876543210|user@okaxis"`).
     */
    fun extractMemberPhone10(userPhone: String, upiId: String = ""): String {
        val primary = normalizeIndianPhone10(userPhone)
        if (isValidIndianMobile10(primary)) return primary
        if (upiId.isNotBlank()) {
            for (part in upiId.split("|", ",", " ")) {
                val handlePrefix = part.trim().substringBefore("@")
                val candidate = normalizeIndianPhone10(handlePrefix)
                if (isValidIndianMobile10(candidate)) return candidate
            }
        }
        return if (isValidIndianMobile10(primary)) primary else ""
    }
}
