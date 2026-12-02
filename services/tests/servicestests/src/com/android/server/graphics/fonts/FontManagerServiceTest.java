/*
 * Copyright (C) 2026 The Android Open Source Project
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

package com.android.server.graphics.fonts;

import static com.google.common.truth.Truth.assertThat;

import static org.junit.Assume.assumeTrue;

import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import android.Manifest;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.graphics.fonts.FontManager;
import android.os.FileUtils;
import android.platform.test.annotations.Presubmit;
import android.security.FileIntegrityManager;
import android.security.Flags;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import androidx.test.InstrumentationRegistry;
import androidx.test.filters.SmallTest;
import androidx.test.runner.AndroidJUnit4;

import com.android.internal.security.VerityUtils;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.mockito.InOrder;

import java.io.File;
import java.io.IOException;

@Presubmit
@SmallTest
@RunWith(AndroidJUnit4.class)
public final class FontManagerServiceTest {
    private static final String PROBE_FILE = ".fsverity-probe";

    @Rule
    public final TemporaryFolder mFolder = new TemporaryFolder(
            InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir());

    private final UpdatableFontDir.FsverityUtil mVerity =
            mock(UpdatableFontDir.FsverityUtil.class);

    @Test
    public void legacyDevice_withVerityAndStatx_isSupportedAndCleansProbe() throws Exception {
        File dir = mFolder.newFolder();
        File probe = new File(dir, PROBE_FILE);
        String staleContents = "left by a previous interrupted probe";
        FileUtils.stringToFile(probe, staleContents);
        String path = probe.getAbsolutePath();
        doAnswer(invocation -> {
            assertThat(probe.isFile()).isTrue();
            assertThat(FileUtils.readTextFile(probe, 0, null)).isNotEqualTo(staleContents);
            assertThat(Os.stat(path).st_mode & 0777).isEqualTo(0600);
            return null;
        }).when(mVerity).setUpFsverity(path);
        doAnswer(invocation -> {
            assertThat(probe.isFile()).isTrue();
            return true;
        }).when(mVerity).hasFsverity(path);

        assertThat(status(false, false, dir)).isEqualTo(FontManager.RESULT_SUCCESS);

        InOrder calls = inOrder(mVerity);
        calls.verify(mVerity).setUpFsverity(path);
        calls.verify(mVerity).hasFsverity(path);
        calls.verifyNoMoreInteractions();
        assertThat(dir.list()).isEmpty();
    }

    @Test
    public void legacyDevice_unsupportedIoctl_reportsUnsupportedAndCleansProbe() throws Exception {
        assertEnableFailure(OsConstants.EOPNOTSUPP, FontManager.RESULT_ERROR_FS_VERITY_UNSUPPORTED);
    }

    @Test
    public void legacyDevice_verityNotVisible_reportsVerificationFailureAndCleansProbe()
            throws Exception {
        File dir = mFolder.newFolder();
        String path = new File(dir, PROBE_FILE).getAbsolutePath();

        assertThat(status(false, false, dir))
                .isEqualTo(FontManager.RESULT_ERROR_VERIFICATION_FAILURE);

        InOrder calls = inOrder(mVerity);
        calls.verify(mVerity).setUpFsverity(path);
        calls.verify(mVerity).hasFsverity(path);
        calls.verifyNoMoreInteractions();
        assertThat(dir.list()).isEmpty();
    }

    @Test
    public void legacyDevice_noSpace_reportsStorageErrorAndCleansProbe() throws Exception {
        assertEnableFailure(OsConstants.ENOSPC, FontManager.RESULT_ERROR_FAILED_TO_WRITE_FONT_FILE);
    }

    @Test
    public void modernDevice_skipsProbe() {
        File missingDir = new File(mFolder.getRoot(), "not-ready");

        assertThat(status(false, true, missingDir)).isEqualTo(FontManager.RESULT_SUCCESS);

        verifyNoInteractions(mVerity);
        assertThat(missingDir.exists()).isFalse();
    }

    @Test
    public void safeMode_overridesLegacyAndModernSupport() {
        File missingDir = new File(mFolder.getRoot(), "not-ready");

        assertThat(status(true, false, missingDir))
                .isEqualTo(FontManager.RESULT_ERROR_FONT_UPDATER_SAFE_MODE);
        assertThat(status(true, true, missingDir))
                .isEqualTo(FontManager.RESULT_ERROR_FONT_UPDATER_SAFE_MODE);

        verifyNoInteractions(mVerity);
        assertThat(missingDir.exists()).isFalse();
    }

    @Test
    public void legacyDevice_missingDirectory_reportsStorageErrorWithoutEnablingVerity() {
        File missingDir = new File(mFolder.getRoot(), "not-ready");

        assertThat(status(false, false, missingDir))
                .isEqualTo(FontManager.RESULT_ERROR_FAILED_TO_WRITE_FONT_FILE);

        verifyNoInteractions(mVerity);
        assertThat(missingDir.exists()).isFalse();
    }

    @Test
    public void strictStatx_detectsVerityEnabledOnAnAppOwnedFile() throws Exception {
        assumeTrue("FileIntegrityManager verity API is disabled", Flags.fsverityApi());
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        FileIntegrityManager integrityManager = instrumentation.getTargetContext()
                .getSystemService(FileIntegrityManager.class);
        assumeTrue("Device does not advertise support for app verity",
                integrityManager.isApkVeritySupported());
        File file = mFolder.newFile();
        FileUtils.stringToFile(file, "verity statx test");
        assertThat(VerityUtils.hasFsverity(file.getAbsolutePath(), false)).isFalse();

        // The app cannot issue FS_IOC_ENABLE_VERITY; use the regular installd broker.
        UiAutomation automation = instrumentation.getUiAutomation();
        automation.adoptShellPermissionIdentity(Manifest.permission.SETUP_FSVERITY);
        try {
            integrityManager.setupFsVerity(file);
        } finally {
            automation.dropShellPermissionIdentity();
        }

        assertThat(VerityUtils.hasFsverity(file.getAbsolutePath(), false)).isTrue();
    }

    private void assertEnableFailure(int errno, int expectedStatus) throws Exception {
        File dir = mFolder.newFolder();
        String path = new File(dir, PROBE_FILE).getAbsolutePath();
        doThrow(new IOException(new ErrnoException("enable verity", errno)))
                .when(mVerity).setUpFsverity(path);

        assertThat(status(false, false, dir)).isEqualTo(expectedStatus);

        InOrder calls = inOrder(mVerity);
        calls.verify(mVerity).setUpFsverity(path);
        calls.verifyNoMoreInteractions();
        assertThat(dir.list()).isEmpty();
    }

    private int status(boolean safeMode, boolean modern, File dir) {
        return FontManagerService.getFontUpdaterStatus(safeMode, modern, dir, path -> {
            mVerity.setUpFsverity(path);
            return mVerity.hasFsverity(path);
        });
    }
}
