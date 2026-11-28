package com.macrofish.app

import java.security.MessageDigest

object Keys {
    private fun a() = "8b7fc4a0110c4adb"
    private fun b() = "881a798f96f59231"
    private fun c() = "78319d0241e383dd"
    private fun d() = "60e85f04ff301c6a"

    fun ok(input: String): Boolean {
        val norm = input.trim().lowercase()
        val md = MessageDigest.getInstance("SHA-256")
        val hex = md.digest(("mf|" + norm + "|fisch").toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return hex == a() + b() + c() + d()
    }
}
