package com.example.artcompat.beans

object Introspector {
    @JvmStatic
    fun decapitalize(name: String?): String? {
        if (name.isNullOrEmpty()) return name
        if (name.length > 1 && Character.isUpperCase(name[1]) && Character.isUpperCase(name[0])) {
            return name
        }
        val chars = name.toCharArray()
        chars[0] = Character.toLowerCase(chars[0])
        return String(chars)
    }
}
