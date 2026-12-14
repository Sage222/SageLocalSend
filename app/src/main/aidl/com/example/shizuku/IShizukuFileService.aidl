package com.example.shizuku;

import android.os.ParcelFileDescriptor;

interface IShizukuFileService {
    void destroy() = 16777114;

    String listDirectoryJson(String absolutePath) = 1;

    String scanRecursiveJson(String rootAbsolutePath, String relativePrefix) = 2;

    String statFileJson(String absolutePath) = 3;

    ParcelFileDescriptor openFileRead(String absolutePath) = 4;

    ParcelFileDescriptor openFileWrite(String absolutePath, boolean overwrite) = 5;

    ParcelFileDescriptor scanRecursiveStream(String rootAbsolutePath, String relativePrefix) = 6;

    ParcelFileDescriptor listDirectoryStream(String absolutePath) = 7;
}
