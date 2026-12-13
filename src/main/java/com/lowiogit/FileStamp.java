package com.lowiogit;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;

/** 只读取元数据。缺失与无权访问必须区分。 */
record FileStamp(Object key, FileTime created, FileTime modified, long size, boolean directory) {
    static FileStamp read(Path path) throws IOException {
        try {
            var a = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return new FileStamp(a.fileKey(), a.creationTime(), a.lastModifiedTime(), a.size(), a.isDirectory());
        } catch (NoSuchFileException absent) {
            return null;
        }
    }
}
