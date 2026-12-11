// SPDX-License-Identifier: Apache-2.0
package com.android.server.appbackup;

import android.app.appbackup.BackupRecord;
import android.os.FileUtils;
import android.os.ParcelFileDescriptor;
import com.android.server.pm.Installer;
import com.android.server.pm.Installer.InstallerException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Validates untrusted cloud archives before publishing them to installd. */
final class AppBackupImport {
    private static final long MAX_BYTES = 8L * 1024 * 1024 * 1024;
    private static final java.util.concurrent.Semaphore SLOT =
            new java.util.concurrent.Semaphore(1);

    static String importArchive(Installer installer, ParcelFileDescriptor descriptor,
            int userId, char[] passphrase) throws IOException, InstallerException {
        if (descriptor == null) throw new IOException("Missing archive descriptor");
        // Pipes and devices can hold a Binder thread indefinitely. Accept regular files only.
        try (var input = new ParcelFileDescriptor.AutoCloseInputStream(descriptor)) {
            final long size = descriptor.getStatSize();
            if (size <= 0 || size > MAX_BYTES) throw new IOException("Invalid archive size");
            if (!SLOT.tryAcquire()) throw new IOException("Another archive import is running");
            File staged = null;
            try {
                final File staging = stagingDirectory();
                staged = File.createTempFile("cloud-import-", ".vbak", staging);
                try (var output = new FileOutputStream(staged)) {
                    final byte[] buffer = new byte[64 * 1024];
                    long copied = 0;
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        copied += count;
                        if (copied > MAX_BYTES || copied > size) {
                            throw new IOException("Archive grew during import");
                        }
                        output.write(buffer, 0, count);
                    }
                    if (copied != size) throw new IOException("Truncated archive");
                    output.getFD().sync();
                }
                final BackupRecord record = BackupManifest.recordFromJson(
                        BackupArchive.readManifest(staged),
                        "/data/media/" + userId + "/AppDataBackup");
                if (record.getUserId() != userId
                        || !record.getId().matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}")
                        || !record.getPackageName().matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")) {
                    throw new IOException("Invalid archive identity or source user");
                }
                BackupArchive.verify(staged, passphrase);
                // Importing the same cloud snapshot again is safe; never replace a different backup.
                final String[] existing = installer.listBackupArchives(userId);
                if (existing == null) throw new IOException("Cannot list existing archives");
                for (String id : existing) {
                    if (!id.equals(record.getId())) continue;
                    final ParcelFileDescriptor old = installer.openBackupArchive(userId, id);
                    if (old == null) throw new IOException("Existing archive disappeared");
                    try (var previous = new ParcelFileDescriptor.AutoCloseInputStream(old);
                            var candidate = new FileInputStream(staged)) {
                        if (!MessageDigest.isEqual(digest(previous), digest(candidate))) {
                            throw new IOException("A different archive already has this identity");
                        }
                    }
                    return id;
                }
                try (var archive = ParcelFileDescriptor.open(staged,
                        ParcelFileDescriptor.MODE_READ_ONLY)) {
                    installer.publishBackupArchive(userId, record.getId(), archive);
                }
                return record.getId();
            } finally {
                if (staged != null) staged.delete();
                SLOT.release();
            }
        }
    }

    static File stagingDirectory() throws IOException {
        final File staging = new File("/data/system/app_backup_staging");
        if (!staging.getCanonicalPath().equals(staging.getAbsolutePath())) {
            throw new IOException("Invalid application backup staging path");
        }
        if (!staging.isDirectory() && !staging.mkdirs()) {
            throw new IOException("Cannot create private staging directory");
        }
        if (FileUtils.setPermissions(staging.getPath(), 0700, -1, -1) != 0) {
            throw new IOException("Cannot protect staging directory");
        }
        return staging;
    }

    private static byte[] digest(InputStream input) throws IOException {
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IOException(error);
        }
        final byte[] buffer = new byte[64 * 1024];
        int count;
        long total = 0;
        while ((count = input.read(buffer)) != -1) {
            total += count;
            if (total > MAX_BYTES) throw new IOException("Archive exceeds size limit");
            digest.update(buffer, 0, count);
        }
        return digest.digest();
    }
}
