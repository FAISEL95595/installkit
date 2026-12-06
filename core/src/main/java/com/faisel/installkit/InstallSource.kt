package com.faisel.installkit

import android.net.Uri
import java.io.File

sealed class InstallSource {
    class FromFile(val file: File) : InstallSource()
    class FromUri(val uri: Uri) : InstallSource()
    class FromSplitFiles(val files: List<File>) : InstallSource()
    class FromSplitUris(val uris: List<Uri>) : InstallSource()

    companion object {
        @JvmStatic
        fun of(file: File): InstallSource = FromFile(file)

        @JvmStatic
        fun of(uri: Uri): InstallSource = FromUri(uri)

        @JvmStatic
        fun ofSplits(files: List<File>): InstallSource = FromSplitFiles(files)

        @JvmStatic
        fun ofSplitUris(uris: List<Uri>): InstallSource = FromSplitUris(uris)
    }
}
