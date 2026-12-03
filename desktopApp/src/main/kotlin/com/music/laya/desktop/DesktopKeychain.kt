package com.music.laya.desktop

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference

/**
 * The macOS login keychain, for secrets that must never sit in a file, a preference or a log:
 * the WireGuard profile (it carries the private key). Generic-password items under [SERVICE].
 *
 * Uses Security.framework directly through JNA: the `security` command would put the secret on a
 * command line, where any process can read it.
 */
object DesktopKeychain {
    private const val SERVICE = "com.music.laya.desktop"
    private const val ERR_NOT_FOUND = -25300

    @Suppress("FunctionName")
    private interface Security : Library {
        fun SecKeychainFindGenericPassword(
            keychainOrArray: Pointer?, serviceNameLength: Int, serviceName: ByteArray,
            accountNameLength: Int, accountName: ByteArray,
            passwordLength: IntByReference?, passwordData: PointerByReference?, itemRef: PointerByReference?,
        ): Int

        fun SecKeychainAddGenericPassword(
            keychain: Pointer?, serviceNameLength: Int, serviceName: ByteArray,
            accountNameLength: Int, accountName: ByteArray,
            passwordLength: Int, passwordData: ByteArray, itemRef: PointerByReference?,
        ): Int

        fun SecKeychainItemModifyAttributesAndData(itemRef: Pointer, attrList: Pointer?, length: Int, data: ByteArray): Int
        fun SecKeychainItemDelete(itemRef: Pointer): Int
        fun SecKeychainItemFreeContent(attrList: Pointer?, data: Pointer?): Int
    }

    @Suppress("FunctionName")
    private interface CoreFoundation : Library {
        fun CFRelease(ref: Pointer)
    }

    private val security: Security? by lazy {
        if (!DesktopPlatform.isMac) null else runCatching { Native.load("Security", Security::class.java) }.getOrNull()
    }
    private val cf: CoreFoundation? by lazy {
        if (!DesktopPlatform.isMac) null else runCatching { Native.load("CoreFoundation", CoreFoundation::class.java) }.getOrNull()
    }

    val available: Boolean get() = security != null

    /** The secret stored under [account], or null when there is none or it cannot be read. */
    fun read(account: String): ByteArray? {
        val sec = security ?: return null
        val service = SERVICE.toByteArray()
        val acct = account.toByteArray()
        val length = IntByReference()
        val data = PointerByReference()
        val status = sec.SecKeychainFindGenericPassword(null, service.size, service, acct.size, acct, length, data, null)
        if (status != 0) return null
        return try {
            data.value.getByteArray(0, length.value)
        } finally {
            // Zero the copy the framework handed us before freeing it.
            data.value.setMemory(0, length.value.toLong(), 0)
            sec.SecKeychainItemFreeContent(null, data.value)
        }
    }

    /** Creates or replaces the secret under [account]. */
    fun write(account: String, secret: ByteArray): Boolean {
        val sec = security ?: return false
        val service = SERVICE.toByteArray()
        val acct = account.toByteArray()
        val item = PointerByReference()
        val found = sec.SecKeychainFindGenericPassword(null, service.size, service, acct.size, acct, null, null, item)
        return if (found == 0) {
            try {
                sec.SecKeychainItemModifyAttributesAndData(item.value, null, secret.size, secret) == 0
            } finally {
                cf?.CFRelease(item.value)
            }
        } else {
            sec.SecKeychainAddGenericPassword(null, service.size, service, acct.size, acct, secret.size, secret, null) == 0
        }
    }

    /** Removes the secret under [account]; true when it is gone (or was never there). */
    fun delete(account: String): Boolean {
        val sec = security ?: return false
        val service = SERVICE.toByteArray()
        val acct = account.toByteArray()
        val item = PointerByReference()
        val found = sec.SecKeychainFindGenericPassword(null, service.size, service, acct.size, acct, null, null, item)
        if (found == ERR_NOT_FOUND) return true
        if (found != 0) return false
        return try {
            sec.SecKeychainItemDelete(item.value) == 0
        } finally {
            cf?.CFRelease(item.value)
        }
    }
}
