package com.zenderx.fileshare

import android.net.Uri

object ContentUris {
    fun withAppendedPath(base: Uri, id: String): Uri {
        return Uri.withAppendedPath(base, id)
    }
}
