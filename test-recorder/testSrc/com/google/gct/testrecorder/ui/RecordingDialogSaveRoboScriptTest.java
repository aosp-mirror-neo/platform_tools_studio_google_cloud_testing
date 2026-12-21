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
import static org.mockito.Mockito.mock;

import com.android.ddmlib.IDevice;
import com.android.testutils.VirtualTimeScheduler;
import com.android.tools.analytics.LoggedUsage;
import com.android.tools.analytics.TestUsageTracker;
import com.android.tools.analytics.UsageTracker;
import com.android.tools.idea.testing.AndroidProjectRule;
import com.google.gct.testrecorder.event.ElementDescriptor;
import com.google.gct.testrecorder.event.TestRecorderEvent;
import com.google.wireless.android.sdk.stats.AndroidStudioEvent;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.ui.TestDialogManager;
import com.intellij.openapi.util.Disposer;
import com.intellij.testFramework.EdtTestUtil;
import com.intellij.util.ui.UIUtil;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Collectors;
import javax.swing.JRootPane;
import org.jetbrains.android.facet.AndroidFacet;
import org.jetbrains.annotations.Nullable;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests what the OK button of {@link RecordingDialog} does when recording a Robo script. */
@RunWith(JUnit4.class)
public class RecordingDialogSaveRoboScriptTest {

  private static final String SAVED_ELEMENT = "\"resourceId\": \"com.example.app:id/save\"";

  @Rule
  public AndroidProjectRule myProjectRule = AndroidProjectRule.inMemory();

  @Rule
  public TemporaryFolder myTemporaryFolder = new TemporaryFolder();

  private final CountDownLatch myRecordingFinished = new CountDownLatch(1);
  private final List<String> myShownMessages = new ArrayList<>();
  private TestUsageTracker myUsageTracker;
  private TestRecordingDialog myDialog;

  @Before
  public void setUp() {
    myUsageTracker = new TestUsageTracker(new VirtualTimeScheduler());
    UsageTracker.setWriterForTest(myUsageTracker);
    TestDialogManager.setTestDialog(message -> {
      myShownMessages.add(message);
      return Messages.OK;
    }, myProjectRule.getTestRootDisposable());

    TestRecorderEvent click = new TestRecorderEvent(TestRecorderEvent.VIEW_CLICK, 1484950638081L);
    click.addElementDescriptor(new ElementDescriptor("android.widget.Button", -1, -1, -1, "com.example.app:id/save", "", "Save"));
    EdtTestUtil.runInEdtAndWait(() -> {
      myDialog = new TestRecordingDialog(AndroidFacet.getInstance(myProjectRule.getModule()), myRecordingFinished);
      myDialog.onEvent(click);
      // The dialog adds the recorded action in a later EDT event.
      UIUtil.dispatchAllInvocationEvents();
    });
  }

  @After
  public void tearDown() throws Exception {
    if (myDialog != null) {
      EdtTestUtil.runInEdtAndWait(() -> Disposer.dispose(myDialog.getDisposable()));
    }
    myUsageTracker.close();
    UsageTracker.cleanAfterTesting();
  }

  @Test
  public void doOKAction_whenRoboScriptSaved_writesScriptAndClosesDialog() throws Exception {
    File scriptFile = new File(myTemporaryFolder.getRoot(), "MainActivity_robo_script.json");
    myDialog.setChosenFile(scriptFile);

    pressOk();

    assertThat(Files.readString(scriptFile.toPath())).contains(SAVED_ELEMENT);
    assertThat(myShownMessages).isEmpty();
    assertThat(myDialog.isOK()).isTrue();
    assertThat(myRecordingFinished.getCount()).isEqualTo(0);
    assertThat(loggedTestRecorderEvents()).containsExactly(AndroidStudioEvent.EventKind.TEST_RECORDER_SAVE_ROBO_SCRIPT);
  }

  @Test
  public void doOKAction_whenSavingFails_showsErrorAndKeepsDialogOpen() throws Exception {
    // A directory cannot be written as a file.
    myDialog.setChosenFile(myTemporaryFolder.newFolder("not_a_file"));

    pressOk();

    assertThat(myShownMessages).hasSize(1);
    assertThat(myShownMessages.get(0)).contains("not_a_file");
    assertThat(myDialog.isOK()).isFalse();
    assertThat(myDialog.isDisposed()).isFalse();
    assertThat(myRecordingFinished.getCount()).isEqualTo(1);
    assertThat(loggedTestRecorderEvents()).isEmpty();
  }

  @Test
  public void doOKAction_whenSavingSucceedsAfterFailure_closesDialogAndLogsOneSave() throws Exception {
    myDialog.setChosenFile(myTemporaryFolder.newFolder("not_a_file"));
    pressOk();
    File scriptFile = new File(myTemporaryFolder.getRoot(), "MainActivity_robo_script.json");
    myDialog.setChosenFile(scriptFile);

    pressOk();

    assertThat(Files.readString(scriptFile.toPath())).contains(SAVED_ELEMENT);
    assertThat(myDialog.isOK()).isTrue();
    assertThat(myRecordingFinished.getCount()).isEqualTo(0);
    assertThat(loggedTestRecorderEvents()).containsExactly(AndroidStudioEvent.EventKind.TEST_RECORDER_SAVE_ROBO_SCRIPT);
  }

  @Test
  public void doOKAction_whenFileChooserCancelled_keepsDialogOpenWithoutError() {
    myDialog.setChosenFile(null);

    pressOk();

    assertThat(myShownMessages).isEmpty();
    assertThat(myDialog.isOK()).isFalse();
    assertThat(myDialog.isDisposed()).isFalse();
    assertThat(myRecordingFinished.getCount()).isEqualTo(1);
    assertThat(loggedTestRecorderEvents()).isEmpty();
  }

  /** Presses OK the way the button of this modeless dialog does: on the EDT, without the write-intent lock. */
  private void pressOk() {
    EdtTestUtil.runInEdtAndWait(() -> myDialog.doOKAction(), false);
  }

  private List<AndroidStudioEvent.EventKind> loggedTestRecorderEvents() {
    return myUsageTracker.getUsages().stream()
      .map(LoggedUsage::getStudioEvent)
      .filter(event -> event.getCategory() == AndroidStudioEvent.EventCategory.TEST_RECORDER)
      .map(AndroidStudioEvent::getKind)
      .collect(Collectors.toList());
  }

  /** A Robo script recording dialog that takes the file to save to from the test instead of asking the user. */
  private static class TestRecordingDialog extends RecordingDialog {
    @Nullable private File myChosenFile;

    TestRecordingDialog(AndroidFacet facet, CountDownLatch recordingFinished) {
      super(facet, mock(IDevice.class), "com.example.app", "com.example.app.MainActivity", false, recordingFinished);
    }

    void setChosenFile(@Nullable File chosenFile) {
      myChosenFile = chosenFile;
    }

    @Override
    @Nullable
    File chooseRoboScriptFile() {
      return myChosenFile;
    }

    @Override
    public JRootPane getRootPane() {
      // The headless dialog that tests get has no root pane, but the RecordingDialog constructor needs one.
      return new JRootPane();
    }
  }
}
