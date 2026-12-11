/*
 * Copyright (C) 2026 VoltageOS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.server.appbackup;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.ActivityManager;
import android.app.appbackup.AppDataBackupRestoreManager;
import android.app.appbackup.BackupRecord;
import android.app.appbackup.BackupResult;
import android.content.IIntentReceiver;
import android.content.IIntentSender;
import android.content.Intent;
import android.content.IntentSender;
import android.content.Context;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageInstaller.Session;
import android.content.pm.PackageInstaller.SessionParams;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import android.util.Slog;

import com.android.server.pm.Installer;
import com.android.server.pm.Installer.InstallerException;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

public class RestoreEngine {

    private static final String TAG = "AppDataRestoreEngine";
    private static final int BUFFER_SIZE = 64 * 1024;
    private static final String CE_SNAPSHOT_ROOT = "/data/misc_ce";
    private static final String DE_SNAPSHOT_ROOT = "/data/misc_de";

    private static final int TAR_BLOCK_SIZE = 512;
    private static final int TAR_NAME_OFFSET = 0;
    private static final int TAR_NAME_LEN = 100;
    private static final int TAR_SIZE_OFFSET = 124;
    private static final int TAR_SIZE_LEN = 12;
    private static final int TAR_TYPE_OFFSET = 156;
    private static final int TAR_LINKNAME_OFFSET = 157;
    private static final int TAR_LINKNAME_LEN = 100;

    private final Context mContext;
    private final PackageManager mPm;
    private final ActivityManager mAm;
    private final Installer mInstaller;
    private volatile boolean mCancelled = false;

    public RestoreEngine(@NonNull Context context, @NonNull Installer installer) {
        mContext = context;
        mPm = context.getPackageManager();
        mAm = context.getSystemService(ActivityManager.class);
        mInstaller = installer;
    }

    public void cancel() { mCancelled = true; }

    @NonNull
    public BackupResult restorePackage(@NonNull BackupRecord record, int userId,
            @Nullable char[] passphrase, int components) {
        final int comps = (components == 0)
                ? AppDataBackupRestoreManager.COMPONENT_ALL : components;
        final String packageName = record.getPackageName();
        final String archiveId = record.getId();

        final File stagingRoot;
        try {
            stagingRoot = AppBackupImport.stagingDirectory();
        } catch (IOException error) {
            return BackupResult.failure(BackupResult.ERROR_IO, "Cannot prepare private restore directory");
        }
        final File stagedVbak = new File(stagingRoot,
                "." + archiveId + ".restore" + BackupArchive.EXTENSION);
        stagedVbak.delete();

        try {
            final ParcelFileDescriptor pfd;
            try {
                pfd = mInstaller.openBackupArchive(userId, archiveId);
            } catch (InstallerException e) {
                return BackupResult.failure(BackupResult.ERROR_IO,
                        "Backup archive not available: " + e.getMessage());
            }
            if (pfd == null) {
                return BackupResult.failure(BackupResult.ERROR_IO,
                        "Cannot open backup archive: " + archiveId);
            }
            try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pfd);
                    OutputStream out = new FileOutputStream(stagedVbak)) {
                pipe(in, out);
            } catch (IOException e) {
                return BackupResult.failure(BackupResult.ERROR_IO,
                        "Cannot stage backup archive: " + e.getMessage());
            }

            final File archiveFile = stagedVbak;

            try {
                final org.json.JSONObject manifestJson = BackupArchive.readManifest(archiveFile);
                final BackupRecord storedRecord = BackupManifest.recordFromJson(manifestJson,
                        record.getBackupDir());
                if (!storedRecord.getId().equals(record.getId())
                        || !storedRecord.getPackageName().equals(packageName)
                        || storedRecord.getUserId() != userId) {
                    return BackupResult.failure(BackupResult.ERROR_CHECKSUM_MISMATCH,
                        "Manifest ID/package/user mismatch");
                }
            } catch (IOException e) {
                return BackupResult.failure(BackupResult.ERROR_IO,
                        "Cannot read backup header: " + e);
            }

            try { checkCancelled(); } catch (CancelledException e) {
                return BackupResult.cancelled();
            }

            final File extractDir = new File(stagingRoot, "." + record.getId() + ".restore");
            deleteRecursive(extractDir);
            if (!extractDir.mkdirs()) {
                return BackupResult.failure(BackupResult.ERROR_IO,
                        "Cannot create restore staging dir: " + extractDir);
            }
            try {
                final boolean trustedBackup;
                try {
                    BackupArchive.extract(archiveFile, extractDir, passphrase);
                    // A user can encrypt any input archive. Encryption is not proof that
                    // special AppOps or downgrade authority should be restored.
                    trustedBackup = false;
                } catch (BackupArchive.BadPassphraseException e) {
                    return BackupResult.failure(BackupResult.ERROR_DECRYPTION_FAILED,
                            "Cannot decrypt backup (wrong passphrase?)");
                } catch (IOException e) {
                    return BackupResult.failure(BackupResult.ERROR_IO,
                            "Failed to unpack backup: " + e.getMessage());
                }
                return doRestore(record, userId, extractDir, trustedBackup, comps);
            } finally {
                deleteRecursive(extractDir);
            }
        } finally {
            stagedVbak.delete();
        }
    }

    @NonNull
    private BackupResult doRestore(@NonNull BackupRecord record, int userId,
            @NonNull File archiveDir, boolean trustedBackup, int components) {
        final String packageName = record.getPackageName();

        try { checkCancelled(); } catch (CancelledException e) {
            return BackupResult.cancelled();
        }

        try {
            final var policy = mContext.getSystemService(android.app.admin.DevicePolicyManager.class);
            if (policy != null && policy.packageHasActiveAdmins(packageName, userId)) {
                return BackupResult.failure(BackupResult.ERROR_IO,
                        "Device administrator applications cannot be restored");
            }
        } catch (RuntimeException failure) {
            return BackupResult.failure(BackupResult.ERROR_IO, "Cannot check device administration policy");
        }
        try {
            final PackageInfo existing = mPm.getPackageInfoAsUser(packageName, 0, userId);
            if (existing.applicationInfo == null
                    || (existing.applicationInfo.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0) {
                return BackupResult.failure(BackupResult.ERROR_IO,
                        "System applications cannot be restored through this service");
            }
        } catch (PackageManager.NameNotFoundException absent) {
            // A user application can be installed from its archived APK.
        }
        if ((components & AppDataBackupRestoreManager.COMPONENT_APK) == 0) {
            final File base = new File(archiveDir, "base.apk");
            final String signingError = base.isFile()
                    ? checkSigningCertificate(base, packageName, userId)
                    : "Data-only restore requires an archived APK to verify signing identity";
            if (signingError != null) {
                return BackupResult.failure(BackupResult.ERROR_INSTALL_FAILED, signingError);
            }
        }

        // Validate every requested data archive before installing APKs or changing any data.
        try {
            final String[] names = {"data_ce.tar", "data_de.tar", "data_ext.tar"};
            final String[] labels = {"CE", "DE", "external"};
            final int[] masks = {AppDataBackupRestoreManager.COMPONENT_CE_DATA,
                    AppDataBackupRestoreManager.COMPONENT_DE_DATA,
                    AppDataBackupRestoreManager.COMPONENT_EXTERNAL};
            for (int i = 0; i < names.length; i++) {
                final File data = new File(archiveDir, names[i]);
                if ((components & masks[i]) != 0 && data.exists()) {
                    assertTarEntriesSafe(data, labels[i], packageName);
                }
            }
        } catch (IOException invalid) {
            return BackupResult.failure(BackupResult.ERROR_CHECKSUM_MISMATCH,
                    "Invalid application data archive: " + invalid.getMessage());
        }

        final BackupResult installResult =
                (components & AppDataBackupRestoreManager.COMPONENT_APK) != 0
                        ? installApks(archiveDir, packageName, userId, trustedBackup)
                        : BackupResult.ok();
        if (!installResult.isSuccess()) {
            return installResult;
        }

        try { checkCancelled(); } catch (CancelledException e) {
            return BackupResult.cancelled();
        }

        try {
            mAm.forceStopPackageAsUser(packageName, userId);
        } catch (Exception e) {
            return BackupResult.failure(BackupResult.ERROR_IO,
                    "Cannot stop application before restoring its data");
        }

        boolean partial = record.getState() != BackupRecord.STATE_OK;

        final int appId;
        final int restoredUid;
        final int pccId;
        final String seInfo;
        try {
            final PackageInfo installed = mPm.getPackageInfoAsUser(packageName, 0, userId);
            restoredUid = installed.applicationInfo.uid;
            appId = android.os.UserHandle.getAppId(restoredUid);
            pccId = installed.applicationInfo.pccUid > 0
                    ? android.os.UserHandle.getAppId(installed.applicationInfo.pccUid) : 0;
            seInfo = installed.applicationInfo.seInfo;
        } catch (PackageManager.NameNotFoundException e) {
            return BackupResult.failure(BackupResult.ERROR_PACKAGE_NOT_FOUND,
                    "Installed package missing after APK restore: " + packageName);
        }

        final File ceArchive = new File(archiveDir, "data_ce.tar");
        if (ceArchive.exists()
                && (components & AppDataBackupRestoreManager.COMPONENT_CE_DATA) != 0) {
            try {
                restoreInternalData(ceArchive, packageName, userId, Installer.FLAG_STORAGE_CE,
                        appId, pccId, seInfo);
            } catch (IOException e) {
                Slog.e(TAG, "CE restore failed; see rollback result", e);
                partial = true;
            }
        }

        try { checkCancelled(); } catch (CancelledException e) {
            return BackupResult.cancelled();
        }

        final File deArchive = new File(archiveDir, "data_de.tar");
        if (deArchive.exists()
                && (components & AppDataBackupRestoreManager.COMPONENT_DE_DATA) != 0) {
            try {
                restoreInternalData(deArchive, packageName, userId, Installer.FLAG_STORAGE_DE,
                        appId, pccId, seInfo);
            } catch (IOException e) {
                Slog.e(TAG, "DE restore failed; see rollback result", e);
                partial = true;
            }
        }

        final File extArchive = new File(archiveDir, "data_ext.tar");
        if (extArchive.exists()
                && (components & AppDataBackupRestoreManager.COMPONENT_EXTERNAL) != 0) {
            try (ParcelFileDescriptor pfd = ParcelFileDescriptor.open(extArchive,
                    ParcelFileDescriptor.MODE_READ_ONLY)) {
                assertTarEntriesSafe(extArchive, "external", packageName);
                mInstaller.untarAppDataExternal(packageName, userId, pfd);
            } catch (IOException | InstallerException e) {
                Slog.w(TAG, "External data restore failed for " + packageName + ": " + e);
                partial = true;
            }
        }

        try {
            AppMetadataBackup.restorePermissions(mContext, packageName, userId,
                    new File(archiveDir, AppMetadataBackup.FILE_PERMISSIONS));
            AppMetadataBackup.restoreAppOps(mContext, packageName, restoredUid,
                    new File(archiveDir, AppMetadataBackup.FILE_APPOPS), trustedBackup);
            // Hardware and SettingsProvider identities are not migrated by this service.
        } catch (RuntimeException e) {
            Slog.w(TAG, "Metadata restore failed for " + packageName + ": " + e);
            partial = true;
        }

        return partial
                ? BackupResult.partial("Data restore completed with errors for " + packageName)
                : BackupResult.ok();
    }

    /** CE/DE failures roll back that component; leave failed rollback snapshots for recovery. */
    private void restoreInternalData(File archive, String packageName, int userId, int flags,
            int appId, int pccId, String seInfo) throws IOException {
        assertTarEntriesSafe(archive, flags == Installer.FLAG_STORAGE_CE ? "CE" : "DE", packageName);
        // RollbackManager allocates positive IDs. Pinned installd accepts negative IDs and its
        // positive-ID garbage collector ignores these short-lived application-restore snapshots.
        final java.security.SecureRandom random = new java.security.SecureRandom();
        int snapshotId;
        do {
            snapshotId = -1 - random.nextInt(Integer.MAX_VALUE);
        } while (getCeSnapshotDir(packageName, userId, snapshotId).getParentFile().exists()
                || getDeSnapshotDir(packageName, userId, snapshotId).getParentFile().exists());
        boolean canRemove = false;
        boolean captured = false;
        try {
            if (!mInstaller.snapshotAppData(packageName, userId, snapshotId, flags)) {
                throw new IOException("Could not snapshot existing application data");
            }
            captured = true;
            checkCancelled();
            try (ParcelFileDescriptor descriptor = ParcelFileDescriptor.open(archive,
                    ParcelFileDescriptor.MODE_READ_ONLY)) {
                mInstaller.untarAppData(packageName, userId, flags, appId, seInfo, descriptor);
            }
            canRemove = true;
        } catch (IOException | InstallerException | RuntimeException error) {
            if (captured) {
                try {
                    if (!mInstaller.restoreAppDataSnapshot(packageName, appId, pccId, seInfo,
                            userId, snapshotId, flags)) {
                        throw new IOException("Rollback service unavailable");
                    }
                    canRemove = true;
                } catch (InstallerException | IOException | RuntimeException rollback) {
                    error.addSuppressed(rollback);
                    Slog.e(TAG, "Rollback failed; retained snapshot " + snapshotId
                            + " for " + packageName + " user " + userId, rollback);
                }
            }
            throw new IOException("Application component restore failed", error);
        } finally {
            if (canRemove) destroySnapshot(packageName, userId, snapshotId, flags);
        }
    }

    private BackupResult installApks(@NonNull File archiveDir,
            @NonNull String packageName, int userId, boolean allowDowngrade) {
        final PackageInstaller installer = mContext.createContextAsUser(
                android.os.UserHandle.of(userId), 0).getPackageManager().getPackageInstaller();
        final SessionParams params = new SessionParams(SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(packageName);
        params.installFlags |= PackageManager.INSTALL_REPLACE_EXISTING;
        if (allowDowngrade) {
            params.installFlags |= PackageManager.INSTALL_ALLOW_DOWNGRADE;
        }
        params.setInstallReason(PackageManager.INSTALL_REASON_USER);

        int sessionId = -1;
        try {
            sessionId = installer.createSession(params);
            try (Session session = installer.openSession(sessionId)) {
                final File baseApk = new File(archiveDir, "base.apk");
                if (!baseApk.isFile()) {
                    abandonSession(installer, sessionId);
                    return BackupResult.failure(BackupResult.ERROR_INSTALL_FAILED,
                            "Backup APK is required to verify application identity");
                }
                final String sigError = checkSigningCertificate(baseApk, packageName, userId);
                if (sigError != null) {
                    abandonSession(installer, sessionId);
                    return BackupResult.failure(BackupResult.ERROR_INSTALL_FAILED, sigError);
                }
                writeApkToSession(session, baseApk, "base.apk");

                final File[] splits = archiveDir.listFiles(
                    f -> f.getName().startsWith("split_")
                        && f.getName().endsWith(".apk"));
                if (splits != null) {
                    for (File split : splits) {
                    writeApkToSession(session, split, split.getName());
                        checkCancelled();
                    }
                }

                final LocalIntentReceiver receiver = new LocalIntentReceiver();
                session.commit(receiver.getIntentSender());
                final Intent result = receiver.getResult(() -> mCancelled);
                final int status = result.getIntExtra(PackageInstaller.EXTRA_STATUS,
                    PackageInstaller.STATUS_FAILURE);
                if (status != PackageInstaller.STATUS_SUCCESS) {
                    abandonSession(installer, sessionId);
                    return BackupResult.failure(BackupResult.ERROR_INSTALL_FAILED,
                            "PackageInstaller returned status=" + status);
                }
            }
            return BackupResult.ok();
        } catch (CancelledException e) {
            if (sessionId != -1) abandonSession(installer, sessionId);
            return BackupResult.cancelled();
        } catch (IOException e) {
            if (sessionId != -1) abandonSession(installer, sessionId);
            return BackupResult.failure(BackupResult.ERROR_IO,
                    "APK install IO error: " + e.getMessage());
        }
    }

    private static void abandonSession(PackageInstaller installer, int sessionId) {
        try {
            installer.abandonSession(sessionId);
        } catch (RuntimeException failed) {
            Slog.w(TAG, "Could not abandon application restore install session", failed);
        }
    }

    @Nullable
    private String checkSigningCertificate(@NonNull File baseApk,
            @NonNull String packageName, int userId) {
        final PackageInfo archived = mPm.getPackageArchiveInfo(baseApk.getAbsolutePath(),
                PackageManager.GET_SIGNING_CERTIFICATES);
        if (archived == null) {
            return "Cannot parse backup APK for " + packageName;
        }
        if (!packageName.equals(archived.packageName)) {
            return "Backup APK package " + archived.packageName
                    + " does not match manifest package " + packageName;
        }
        final PackageInfo installed;
        try {
            installed = mPm.getPackageInfoAsUser(packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES, userId);
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        }
        if (installed.signingInfo == null || archived.signingInfo == null) {
            return "Signing certificate information unavailable";
        }
        final Signature[] installedSigs = installed.signingInfo.getApkContentsSigners();
        final Signature[] archivedSigs = archived.signingInfo.getApkContentsSigners();
        if (installedSigs == null || archivedSigs == null
                || installedSigs.length == 0 || archivedSigs.length == 0) {
            return "Signing certificate information unavailable";
        }
        final Set<Signature> expected = new HashSet<>(Arrays.asList(installedSigs));
        if (installedSigs.length != archivedSigs.length
                || !expected.containsAll(Arrays.asList(archivedSigs))) {
            return "Signing certificate mismatch for " + packageName;
        }
        return null;
    }

    private void writeApkToSession(@NonNull Session session,
            @NonNull File apk, @NonNull String name) throws IOException {
        try (InputStream in = new FileInputStream(apk);
             OutputStream out = session.openWrite(name, 0, apk.length())) {
            pipe(in, out);
            session.fsync(out);
        }
    }

    private void extractTar(@NonNull File archive, @NonNull File destDir) throws IOException {
        try (InputStream tarIn = new FileInputStream(archive)) {
            final byte[] header = new byte[TAR_BLOCK_SIZE];
            while (true) {
                checkCancelled();
                final int read = readFully(tarIn, header);
                if (read < TAR_BLOCK_SIZE) break;

                if (isZeroBlock(header)) {
                    readFully(tarIn, header);
                    break;
                }

                final String name = readString(header, TAR_NAME_OFFSET, TAR_NAME_LEN);
                if (name.isEmpty()) break;

                final long size = readOctal(header, TAR_SIZE_OFFSET, TAR_SIZE_LEN);
                final char type = (char) header[TAR_TYPE_OFFSET];

                final String safeName = sanitizePath(name);
                if (safeName == null) {
                    skipBytes(tarIn, align512(size));
                    continue;
                }

                final File dest = new File(destDir, safeName);

                if (type == '5') {
                    dest.mkdirs();
                } else if (type == '0' || type == '\0') {
                    dest.getParentFile().mkdirs();
                    try (OutputStream out = new FileOutputStream(dest)) {
                        copyBytes(tarIn, out, size);
                    }
                    final long pad = align512(size) - size;
                    if (pad > 0) skipBytes(tarIn, pad);
                } else {
                    skipBytes(tarIn, align512(size));
                }
            }
        } catch (CancelledException e) {
            throw new IOException("Restore cancelled");
        }
    }

    private static int readFully(@NonNull InputStream in, @NonNull byte[] buf) throws IOException {
        int total = 0;
        while (total < buf.length) {
            final int n = in.read(buf, total, buf.length - total);
            if (n == -1) break;
            total += n;
        }
        return total;
    }

    private static void copyBytes(@NonNull InputStream in,
            @NonNull OutputStream out, long count) throws IOException {
        final byte[] buf = new byte[BUFFER_SIZE];
        long remaining = count;
        while (remaining > 0) {
            final int toRead = (int) Math.min(remaining, buf.length);
            final int n = in.read(buf, 0, toRead);
            if (n == -1) throw new IOException("Unexpected end of archive");
            out.write(buf, 0, n);
            remaining -= n;
        }
    }

    private static void skipBytes(@NonNull InputStream in, long count) throws IOException {
        long remaining = count;
        while (remaining > 0) {
            final long skipped = in.skip(remaining);
            if (skipped <= 0) {
                if (in.read() == -1) throw new IOException("Truncated tar entry");
                remaining--;
            } else {
                remaining -= skipped;
            }
        }
    }

    private static long align512(long size) {
        return (size + 511) & ~511L;
    }

    private static boolean isZeroBlock(byte[] block) {
        for (byte b : block) if (b != 0) return false;
        return true;
    }

    private static String readString(byte[] buf, int offset, int maxLen) {
        int end = offset;
        while (end < offset + maxLen && buf[end] != 0) end++;
        return new String(buf, offset, end - offset, java.nio.charset.StandardCharsets.UTF_8);
    }

    private static long readOctal(byte[] buf, int offset, int len) {
        final String s = readString(buf, offset, len).trim();
        if (s.isEmpty()) return 0;
        try {
            return Long.parseLong(s, 8);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String sanitizePath(String rawName) {
        String name = rawName;
        while (name.startsWith("/")) name = name.substring(1);
        for (String segment : name.split("/")) {
            if ("..".equals(segment)) return null;
        }
        return name.isEmpty() ? null : name;
    }

    private static void assertTarEntriesSafe(@NonNull File archive, @NonNull String label,
            @NonNull String packageName) throws IOException {
        // Accept exactly the ustar subset produced by installd. Reject before data replacement;
        // long-name records, links and other extensions are not supported by its extractor.
        try (InputStream in = new BufferedInputStream(new FileInputStream(archive))) {
            final byte[] header = new byte[TAR_BLOCK_SIZE];
            final var seen = new java.util.HashSet<String>();
            long total = 0;
            while (true) {
                if (readFully(in, header) != TAR_BLOCK_SIZE) {
                    throw new IOException("Missing tar terminator in " + label);
                }
                if (isZeroBlock(header)) {
                    if (readFully(in, header) != TAR_BLOCK_SIZE || !isZeroBlock(header)) {
                        throw new IOException("Invalid tar terminator in " + label);
                    }
                    int value;
                    while ((value = in.read()) != -1) {
                        if (value != 0) throw new IOException("Unexpected data after tar terminator");
                    }
                    return;
                }
                if (!"ustar".equals(readString(header, 257, 6))
                        || header[262] != 0 || header[263] != '0' || header[264] != '0') {
                    throw new IOException("Unsupported tar format in " + label);
                }
                long checksum = 0;
                for (int i = 0; i < header.length; i++) {
                    checksum += i >= 148 && i < 156 ? 32 : header[i] & 0xff;
                }
                if (checksum != strictOctal(header, 148, 8)) {
                    throw new IOException("Tar header checksum mismatch in " + label);
                }
                final long size = strictOctal(header, TAR_SIZE_OFFSET, TAR_SIZE_LEN);
                final char type = (char) (header[TAR_TYPE_OFFSET] & 0xff);
                if ((type != '0' && type != 0 && type != '5')
                        || (type == '5' && size != 0)
                        || size > 4L * 1024 * 1024 * 1024
                        || size > 8L * 1024 * 1024 * 1024 - total) {
                    throw new IOException("Unsupported tar entry in " + label);
                }
                final String prefix = readString(header, 345, 155);
                final String leaf = readString(header, TAR_NAME_OFFSET, TAR_NAME_LEN);
                String name = prefix.isEmpty() ? leaf : prefix + "/" + leaf;
                if (isUnsafeTarPath(name) || name.isEmpty()) {
                    throw new IOException("Unsafe path in " + label + " tar for " + packageName);
                }
                if (name.endsWith("/")) name = name.substring(0, name.length() - 1);
                for (String part : name.split("/", -1)) {
                    if (part.isEmpty() || part.chars().allMatch(c -> c == '.')) {
                        throw new IOException("Invalid tar path in " + label);
                    }
                }
                if (!seen.add(name) || seen.size() > 100000) {
                    throw new IOException("Duplicate or excessive tar entries in " + label);
                }
                if ("external".equals(label)) {
                    final String top = name.split("/", 2)[0];
                    if (!top.equals("data") && !top.equals("obb") && !top.equals("media")) {
                        throw new IOException("Invalid external data root");
                    }
                }
                total += size;
                skipBytes(in, align512(size));
            }
        }
    }

    private static long strictOctal(byte[] bytes, int offset, int length) throws IOException {
        final String value = readString(bytes, offset, length).trim();
        if (value.isEmpty()) return 0;
        if (!value.matches("[0-7]+")) throw new IOException("Invalid octal tar field");
        try {
            return Long.parseLong(value, 8);
        } catch (NumberFormatException overflow) {
            throw new IOException("Tar size overflow", overflow);
        }
    }

    private static String readLongName(@NonNull InputStream in, long size)
            throws IOException {
        if (size < 0 || size > 64 * 1024) {
            throw new IOException("Implausible long-name record size: " + size);
        }
        final byte[] buf = new byte[(int) size];
        if (readFully(in, buf) != buf.length) {
            throw new IOException("Truncated long-name record");
        }
        skipBytes(in, align512(size) - size);
        int end = buf.length;
        while (end > 0 && buf[end - 1] == 0) end--;
        return new String(buf, 0, end, java.nio.charset.StandardCharsets.UTF_8);
    }

    private static boolean isUnsafeTarPath(@Nullable String rawName) {
        if (rawName == null) return true;
        final String name = rawName.trim();
        if (name.isEmpty()) return false;
        if (name.startsWith("/")) return true;
        for (String segment : name.split("/")) {
            if ("..".equals(segment)) return true;
        }
        return false;
    }

    private static void deleteRecursive(@NonNull File file) {
        if (file.isDirectory()) {
            final File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursive(child);
                }
            }
        }
        file.delete();
    }

    private static File getCeSnapshotDir(String packageName, int userId, int snapshotId) {
        return new File(CE_SNAPSHOT_ROOT + "/" + userId + "/rollback/"
                + snapshotId + "/" + packageName);
    }

    private static File getDeSnapshotDir(String packageName, int userId, int snapshotId) {
        return new File(DE_SNAPSHOT_ROOT + "/" + userId + "/rollback/"
                + snapshotId + "/" + packageName);
    }

    private static void pipe(@NonNull InputStream in, @NonNull OutputStream out)
            throws IOException {
        final byte[] buf = new byte[BUFFER_SIZE];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
    }

    private void checkCancelled() throws CancelledException {
        if (mCancelled) throw new CancelledException();
    }

    static final class CancelledException extends RuntimeException {
        CancelledException() { super("Restore cancelled"); }
    }

    private void destroySnapshot(@NonNull String packageName, int userId, int snapshotId,
            int storageFlags) {
        try {
            mInstaller.destroyAppDataSnapshot(packageName, userId, snapshotId, storageFlags);
        } catch (InstallerException e) {
            Slog.w(TAG, "Failed to destroy restore staging snapshot for " + packageName
                    + " snapshotId=" + snapshotId, e);
        }
    }

    private static boolean isDebugEnabled() {
        return Log.isLoggable(TAG, Log.DEBUG) || Log.isLoggable(TAG, Log.VERBOSE);
    }

    private static final class LocalIntentReceiver {
        private final Object mLock = new Object();
        private Intent mResult;

        private final IIntentSender.Stub mLocalSender = new IIntentSender.Stub() {
            @Override
            public void send(int code, Intent intent, String resolvedType,
                    IBinder whitelistToken, IIntentReceiver finishedReceiver,
                    String requiredPermission, Bundle options) {
                synchronized (mLock) {
                    mResult = intent;
                    mLock.notifyAll();
                }
            }
        };

        IntentSender getIntentSender() {
            return new IntentSender((IIntentSender) mLocalSender);
        }

        Intent getResult(java.util.function.BooleanSupplier cancelled)
                throws IOException, CancelledException {
            final long deadline = android.os.SystemClock.elapsedRealtime() + 5 * 60 * 1000L;
            synchronized (mLock) {
                while (mResult == null) {
                    if (cancelled.getAsBoolean()) throw new CancelledException();
                    final long remaining = deadline - android.os.SystemClock.elapsedRealtime();
                    if (remaining <= 0) throw new IOException("Application installation timed out");
                    try {
                        mLock.wait(Math.min(remaining, 500L));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new CancelledException();
                    }
                }
                if (cancelled.getAsBoolean()) throw new CancelledException();
                return mResult;
            }
        }
    }
}
