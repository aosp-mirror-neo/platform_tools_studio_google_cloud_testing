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
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;

import com.android.ddmlib.IDevice;
import com.android.testutils.VirtualTimeScheduler;
import com.android.tools.analytics.LoggedUsage;
import com.android.tools.analytics.TestUsageTracker;
import com.android.tools.analytics.UsageTracker;
import com.android.tools.idea.testing.AndroidProjectRule;
import com.google.gct.testrecorder.event.ElementAction;
import com.google.gct.testrecorder.event.ElementDescriptor;
import com.google.gct.testrecorder.event.TestRecorderEvent;
import com.google.wireless.android.sdk.stats.AndroidStudioEvent;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.ui.TestDialogManager;
import com.intellij.openapi.util.Disposer;
import com.intellij.testFramework.EdtTestUtil;
import com.intellij.util.ui.UIUtil;
import java.awt.EventQueue;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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
  private final List<Boolean> myMessagesShownOnUiThread = new ArrayList<>();
  private TestUsageTracker myUsageTracker;
  private TestRecordingDialog myDialog;

  @Before
  public void setUp() {
    myUsageTracker = new TestUsageTracker(new VirtualTimeScheduler());
    UsageTracker.setWriterForTest(myUsageTracker);
    TestDialogManager.setTestDialog(message -> {
      myShownMessages.add(message);
      myMessagesShownOnUiThread.add(EventQueue.isDispatchThread());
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

  @Test
  public void doOKAction_writesScriptOffUiThread() {
    myDialog.setChosenFile(new File(myTemporaryFolder.getRoot(), "MainActivity_robo_script.json"));

    pressOk();

    assertThat(myDialog.getWrittenOnUiThread()).containsExactly(false);
  }

  @Test
  public void doOKAction_whenActionRecordedWhileWriting_showsActionWithoutSavingIt() throws Exception {
    File scriptFile = new File(myTemporaryFolder.getRoot(), "MainActivity_robo_script.json");
    myDialog.setChosenFile(scriptFile);
    TestRecorderEvent lateClick = new TestRecorderEvent(TestRecorderEvent.VIEW_CLICK, 1484950639081L);
    lateClick.addElementDescriptor(new ElementDescriptor("android.widget.Button", -1, -1, -1, "com.example.app:id/late", "", "Late"));
    AtomicInteger actionCountWhileWriting = new AtomicInteger();
    myDialog.setBeforeWrite(() -> {
      myDialog.onEvent(lateClick);
      // The dialog adds the recorded action in a later EDT event, which the EDT can handle only if it is not busy writing the script.
      UIUtil.invokeAndWaitIfNeeded(() -> actionCountWhileWriting.set(myDialog.getAllModelActions().size()));
    });

    pressOk();

    assertThat(actionCountWhileWriting.get()).isEqualTo(2);
    String script = Files.readString(scriptFile.toPath());
    assertThat(script).contains(SAVED_ELEMENT);
    assertThat(script).doesNotContain("com.example.app:id/late");
  }

  @Test
  public void doOKAction_whenWritingThrowsIOException_showsErrorOnUiThreadAndKeepsDialogOpen() {
    myDialog.setChosenFile(new File(myTemporaryFolder.getRoot(), "MainActivity_robo_script.json"));
    myDialog.setBeforeWrite(() -> {
      throw new IOException("No space left on device");
    });

    pressOk();

    assertSavingFailedWith("No space left on device");
  }

  @Test
  public void doOKAction_whenWritingThrowsUncheckedException_showsErrorOnUiThreadAndKeepsDialogOpen() {
    myDialog.setChosenFile(new File(myTemporaryFolder.getRoot(), "MainActivity_robo_script.json"));
    myDialog.setBeforeWrite(() -> {
      throw new IllegalStateException("Cannot look up the class");
    });

    pressOk();

    assertSavingFailedWith("Cannot look up the class");
  }

  @Test
  public void doOKAction_whenWritingIsCancelled_keepsDialogOpenWithoutError() {
    myDialog.setChosenFile(new File(myTemporaryFolder.getRoot(), "MainActivity_robo_script.json"));
    myDialog.setBeforeWrite(() -> {
      throw new ProcessCanceledException();
    });

    assertThrows(ProcessCanceledException.class, this::pressOk);

    assertThat(myShownMessages).isEmpty();
    assertThat(myDialog.isOK()).isFalse();
    assertThat(myDialog.isDisposed()).isFalse();
    assertThat(myRecordingFinished.getCount()).isEqualTo(1);
    assertThat(loggedTestRecorderEvents()).isEmpty();
  }

  @Test
  public void doOKAction_closesDialogAndLogsSaveOnlyAfterScriptIsWritten() {
    myDialog.setChosenFile(new File(myTemporaryFolder.getRoot(), "MainActivity_robo_script.json"));
    AtomicBoolean closedWhileWriting = new AtomicBoolean(true);
    AtomicBoolean recordingFinishedWhileWriting = new AtomicBoolean(true);
    AtomicInteger eventsLoggedWhileWriting = new AtomicInteger(-1);
    myDialog.setBeforeWrite(() -> {
      closedWhileWriting.set(myDialog.isOK());
      recordingFinishedWhileWriting.set(myRecordingFinished.getCount() == 0);
      eventsLoggedWhileWriting.set(loggedTestRecorderEvents().size());
    });

    pressOk();

    assertThat(closedWhileWriting.get()).isFalse();
    assertThat(recordingFinishedWhileWriting.get()).isFalse();
    assertThat(eventsLoggedWhileWriting.get()).isEqualTo(0);
    assertThat(myDialog.isOK()).isTrue();
    assertThat(myRecordingFinished.getCount()).isEqualTo(0);
    assertThat(loggedTestRecorderEvents()).containsExactly(AndroidStudioEvent.EventKind.TEST_RECORDER_SAVE_ROBO_SCRIPT);
  }

  /** Presses OK the way the button of this modeless dialog does: on the EDT, without the write-intent lock. */
  private void pressOk() {
    EdtTestUtil.runInEdtAndWait(() -> myDialog.doOKAction(), false);
  }

  private void assertSavingFailedWith(String message) {
    assertThat(myShownMessages).containsExactly(message);
    assertThat(myMessagesShownOnUiThread).containsExactly(true);
    assertThat(myDialog.isOK()).isFalse();
    assertThat(myDialog.isDisposed()).isFalse();
    assertThat(myRecordingFinished.getCount()).isEqualTo(1);
    assertThat(loggedTestRecorderEvents()).isEmpty();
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
    /** Code that the test runs on the thread that writes the Robo script, right before the script is written. */
    interface BeforeWrite {
      void run() throws IOException;
    }

    @Nullable private File myChosenFile;
    private volatile BeforeWrite myBeforeWrite = () -> {};
    private final List<Boolean> myWrittenOnUiThread = new CopyOnWriteArrayList<>();

    TestRecordingDialog(AndroidFacet facet, CountDownLatch recordingFinished) {
      super(facet, mock(IDevice.class), "com.example.app", "com.example.app.MainActivity", false, recordingFinished);
    }

    void setChosenFile(@Nullable File chosenFile) {
      myChosenFile = chosenFile;
    }

    void setBeforeWrite(BeforeWrite beforeWrite) {
      myBeforeWrite = beforeWrite;
    }

    /** Returns, for each time the Robo script was written, whether that happened on the UI thread. */
    List<Boolean> getWrittenOnUiThread() {
      return myWrittenOnUiThread;
    }

    @Override
    @Nullable
    File chooseRoboScriptFile() {
      return myChosenFile;
    }

    @Override
    void writeRoboScript(File roboScriptFile, List<ElementAction> actions) throws IOException {
      myWrittenOnUiThread.add(EventQueue.isDispatchThread());
      myBeforeWrite.run();
      super.writeRoboScript(roboScriptFile, actions);
    }

    @Override
    public JRootPane getRootPane() {
      // The headless dialog that tests get has no root pane, but the RecordingDialog constructor needs one.
      return new JRootPane();
    }
  }
}
