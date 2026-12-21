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
package com.google.gct.testrecorder.ui;

import static com.google.common.truth.Truth.assertThat;

import com.android.tools.idea.testing.AndroidProjectRule;
import com.intellij.openapi.application.Application;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.TransactionGuard;
import com.intellij.openapi.application.TransactionGuardImpl;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.testFramework.EdtTestUtil;
import com.intellij.testFramework.fixtures.CodeInsightTestFixture;
import java.awt.EventQueue;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.SwingUtilities;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class TestClassNameInputDialogTest {

  @Rule
  public AndroidProjectRule myProjectRule = AndroidProjectRule.inMemory();

  private CodeInsightTestFixture myFixture;

  @Before
  public void setUp() {
    myFixture = myProjectRule.getFixture();
  }

  @Test
  public void isGenerated_onEdt_pathBased() {
    VirtualFile generatedFile = myFixture.getTempDirFixture().createFile("build/generated/Source.java");
    EdtTestUtil.runInEdtAndWait(() -> {
      assertThat(TestClassNameInputDialog.isGenerated(generatedFile, myProjectRule.getProject())).isTrue();
    });
  }

  @Test
  public void isAndroidTest_onEdt_pathBased() {
    VirtualFile androidTestFile = myFixture.getTempDirFixture().createFile("src/androidTest/java/Test.java");
    EdtTestUtil.runInEdtAndWait(() -> {
      assertThat(TestClassNameInputDialog.isAndroidTest(androidTestFile, myProjectRule.getModule())).isTrue();
    });
  }

  @Test
  public void getOrCreateSubdirectoryOnEDT_createsMissingDirs() {
    VirtualFile root = myFixture.getTempDirFixture().getFile(".");
    String[] path = {"a", "b", "c"};

    EdtTestUtil.runInEdtAndWait(() -> {
      VirtualFile created = TestClassNameInputDialog.getOrCreateSubdirectoryOnEDT(root, path, true);
      assertThat(created.getPath()).endsWith("/a/b/c");
      assertThat(root.findFileByRelativePath("a/b/c")).isEqualTo(created);
    });
  }

  @Test
  public void constructor_onLockFreeEdt_preparesEnvironmentWithoutReadLock() throws Exception {
    VirtualFile testSourceRoot = myFixture.getTempDirFixture().findOrCreateDir("src/androidTest/java");
    AtomicReference<TestClassNameInputDialog> dialogRef = new AtomicReference<>();
    try {
      runOnLockFreeEdt(() -> {
        dialogRef.set(new TestClassNameInputDialog(myProjectRule.getModule(), "com.example.MainActivity", testSourceRoot, 0));
      });
      // Drain SwingUtilities.invokeLater(this::updateOKButton) on lock-free EDT.
      runOnLockFreeEdt(() -> {});

      TestClassNameInputDialog dialog = dialogRef.get();
      assertThat(dialog.getTestClassName()).isEqualTo("MainActivityTest");
      assertThat(dialog.myClassNameField.getText()).isEqualTo("MainActivityTest");
      assertThat(dialog.getTestClassParent()).isNotNull();
      assertThat(dialog.getTestClassParent().getVirtualFile().getPath()).endsWith("/src/androidTest/java/com/example");
      assertThat(dialog.isOKActionEnabled()).isTrue();
    }
    finally {
      disposeDialogOnEdt(dialogRef.get());
    }
  }

  @Test
  public void constructor_onLockFreeEdt_skipsExistingJavaAndKotlinTestClasses() throws Exception {
    VirtualFile testSourceRoot = myFixture.getTempDirFixture().findOrCreateDir("src/androidTest/java");
    myFixture.getTempDirFixture().createFile("src/androidTest/java/com/example/MainActivityTest.java", "class MainActivityTest {}");
    myFixture.getTempDirFixture().createFile("src/androidTest/java/com/example/MainActivityTest2.kt", "class MainActivityTest2");

    AtomicReference<TestClassNameInputDialog> dialogRef = new AtomicReference<>();
    try {
      runOnLockFreeEdt(() -> {
        dialogRef.set(new TestClassNameInputDialog(myProjectRule.getModule(), "com.example.MainActivity", testSourceRoot, 0));
      });
      runOnLockFreeEdt(() -> {});

      TestClassNameInputDialog dialog = dialogRef.get();
      assertThat(dialog.getTestClassName()).isEqualTo("MainActivityTest3");
      assertThat(dialog.myClassNameField.getText()).isEqualTo("MainActivityTest3");
      assertThat(dialog.isOKActionEnabled()).isTrue();

      runOnLockFreeEdt(() -> {
        dialog.myClassNameField.setText("MainActivityTest");
        dialog.doOKAction();
      });
      assertThat(dialog.myErrorMessageLabel.getText()).isEqualTo("File already exists.");
      assertThat(dialog.isOK()).isFalse();

      runOnLockFreeEdt(() -> {
        dialog.myClassNameField.setText("123Invalid");
      });
      assertThat(dialog.isOKActionEnabled()).isFalse();

      runOnLockFreeEdt(() -> {
        dialog.myClassNameField.setText("MainActivityTest3");
        dialog.doOKAction();
      });
      assertThat(dialog.isOKActionEnabled()).isTrue();
      assertThat(dialog.isOK()).isTrue();
    }
    finally {
      disposeDialogOnEdt(dialogRef.get());
    }
  }

  private static void disposeDialogOnEdt(TestClassNameInputDialog dialog) throws Exception {
    if (dialog == null) {
      return;
    }
    SwingUtilities.invokeAndWait(() -> {
      if (!dialog.isDisposed()) {
        Disposer.dispose(dialog.getDisposable());
      }
    });
  }

  private static void runOnLockFreeEdt(Runnable action) throws Exception {
    AtomicReference<Throwable> thrown = new AtomicReference<>();
    SwingUtilities.invokeAndWait(() -> {
      try {
        assertLockFreeEdt();
        ((TransactionGuardImpl)TransactionGuard.getInstance()).performUserActivity(() -> {
          assertLockFreeEdt();
          action.run();
        });
      }
      catch (Throwable t) {
        thrown.set(t);
      }
    });
    Throwable t = thrown.get();
    if (t != null) {
      if (t instanceof AssertionError) {
        throw (AssertionError)t;
      }
      if (t instanceof RuntimeException) {
        throw (RuntimeException)t;
      }
      throw new RuntimeException(t);
    }
  }

  private static void assertLockFreeEdt() {
    Application app = ApplicationManager.getApplication();
    assertThat(EventQueue.isDispatchThread()).isTrue();
    assertThat(app.isReadAccessAllowed()).isFalse();
    assertThat(app.isWriteIntentLockAcquired()).isFalse();
  }
}
