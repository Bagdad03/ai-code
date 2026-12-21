package com.openai.codex.jetbrains.bridge

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinBase.FILE_ID_INFO
import com.sun.jna.platform.win32.WinBase.FileIdInfo
import com.sun.jna.platform.win32.WinBase.FileRenameInfo
import com.sun.jna.platform.win32.WinBase.INVALID_HANDLE_VALUE
import com.sun.jna.platform.win32.WinDef.DWORD
import com.sun.jna.platform.win32.WinNT.DELETE
import com.sun.jna.platform.win32.WinNT.FILE_FLAG_OPEN_REPARSE_POINT
import com.sun.jna.platform.win32.WinNT.FILE_READ_ATTRIBUTES
import com.sun.jna.platform.win32.WinNT.FILE_SHARE_DELETE
import com.sun.jna.platform.win32.WinNT.FILE_SHARE_READ
import com.sun.jna.platform.win32.WinNT.FILE_SHARE_WRITE
import com.sun.jna.platform.win32.WinNT.GENERIC_READ
import com.sun.jna.platform.win32.WinNT.HANDLE
import com.sun.jna.platform.win32.WinNT.OPEN_EXISTING
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal class WindowsJavaRenameFile private constructor(private val handle: HANDLE) : AutoCloseable {
    fun moveBack(target: Path, source: Path, saved: ByteArray) {
        // Deny other write and delete handles from verification through the rename.
        open(target, GENERIC_READ or DELETE, FILE_SHARE_READ).use { current ->
            val original = identity()
            val candidate = current.identity()
            if (original.VolumeSerialNumber != candidate.VolumeSerialNumber ||
                !original.FileId.Identifier.contentEquals(candidate.FileId.Identifier) ||
                !Files.isRegularFile(target, NOFOLLOW_LINKS) ||
                !Files.readAllBytes(target).contentEquals(saved)
            ) renameProblem("The destination changed after Apply: $target")
            current.renameTo(source)
        }
    }

    private fun identity(): FILE_ID_INFO = FILE_ID_INFO().also { info ->
        if (!Kernel32.INSTANCE.GetFileInformationByHandleEx(handle, FileIdInfo, info.pointer, DWORD(info.size().toLong()))) {
            throw windowsError("GetFileInformationByHandleEx")
        }
        info.read()
        if (info.FileId.Identifier.all { it.toInt() == 0 }) throw IOException("Windows returned an empty file identifier")
    }

    private fun renameTo(path: Path) {
        val name = windowsPath(path).toByteArray(Charsets.UTF_16LE)
        // FILE_RENAME_INFO has a zeroed ReplaceIfExists flag and a NULL directory handle.
        val lengthOffset = 2L * Native.POINTER_SIZE
        val nameOffset = lengthOffset + Int.SIZE_BYTES
        Memory(nameOffset + name.size + Char.SIZE_BYTES).use { info ->
            info.clear()
            info.setInt(lengthOffset, name.size)
            info.write(nameOffset, name, 0, name.size)
            if (!Kernel32.INSTANCE.SetFileInformationByHandle(handle, FileRenameInfo, info, DWORD(info.size()))) {
                throw windowsError("SetFileInformationByHandle")
            }
        }
    }

    override fun close() {
        Kernel32.INSTANCE.CloseHandle(handle)
    }

    companion object {
        // Keep this handle open across the move so the original ID cannot be recycled.
        fun track(path: Path): WindowsJavaRenameFile =
            open(path, FILE_READ_ATTRIBUTES, FILE_SHARE_READ or FILE_SHARE_WRITE or FILE_SHARE_DELETE)

        private fun open(path: Path, access: Int, share: Int): WindowsJavaRenameFile {
            val handle = Kernel32.INSTANCE.CreateFile(
                windowsPath(path), access, share, null, OPEN_EXISTING, FILE_FLAG_OPEN_REPARSE_POINT, null,
            )
            if (handle == INVALID_HANDLE_VALUE) throw windowsError("CreateFile")
            return WindowsJavaRenameFile(handle)
        }

        private fun windowsPath(path: Path): String {
            val name = path.toString()
            return when {
                name.startsWith("\\\\?\\") -> name
                name.startsWith("\\\\") -> "\\\\?\\UNC\\" + name.substring(2)
                else -> "\\\\?\\" + name
            }
        }

        private fun windowsError(operation: String) = IOException("$operation failed (Windows error ${Native.getLastError()})")
    }
}
