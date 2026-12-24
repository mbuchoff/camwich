package com.mbuchoff.camwich.pairing

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PairStoreTest {
    @Test
    fun `failed partner replacement, Forget pairing, or role writes preserve the earlier pair in memory and storage`() {
        val original = pair("ed153ac1")
        for (replacement in listOf(null, pair("23456abc"), original.withRole(original.role.other(), 1))) {
            val storage = PreferenceFile()
            val store = PairStore(storage.preferences)
            assertTrue(store.write(original))
            storage.unavailable = true
            assertFalse(store.write(replacement))

            assertTrue(original.encode() == PairStore(storage.preferences).read()?.encode(), "The saved pair changed on reopen")
            assertTrue(original.encode() == PairStore(PreferenceFile(storage.onDisk).preferences).read()?.encode(),
                "The saved pair changed after a restart")
        }
    }

    private class PreferenceFile(initial: String? = null) {
        var onDisk = initial
            private set
        private var memory = initial
        var unavailable = false

        val preferences = Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(SharedPreferences::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getString" -> memory
                "edit" -> editor()
                else -> error("Unexpected preference operation")
            }
        } as SharedPreferences

        private fun editor(): SharedPreferences.Editor {
            var value: String? = null
            return Proxy.newProxyInstance(
                javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)
            ) { editor, method, arguments ->
                when (method.name) {
                    "putString" -> {
                        value = arguments[1] as String?
                        editor
                    }
                    "commit" -> {
                        memory = value
                        if (!unavailable) onDisk = memory
                        !unavailable
                    }
                    else -> error("Unexpected editor operation")
                }
            } as SharedPreferences.Editor
        }
    }

    private fun pair(id: String): Pairing {
        val camera = Phone("ad130aaa", "Camera", "A".repeat(43))
        val remote = Phone(id, "Remote", "B".repeat(43))
        val response = Tap.respond(camera, null, Tap.request(remote, null), accepting = true, recording = false)
        return Tap.readReply(remote, camera.hello(null), null, response.response)
    }
}
