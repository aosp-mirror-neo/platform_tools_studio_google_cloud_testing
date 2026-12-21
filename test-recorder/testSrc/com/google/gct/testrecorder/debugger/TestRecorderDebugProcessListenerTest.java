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
package com.google.gct.testrecorder.debugger;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.android.ddmlib.AndroidDebugBridge;
import com.android.ddmlib.Client;
import com.android.ddmlib.IDevice;
import com.android.tools.idea.adb.AdbService;
import com.android.tools.idea.testing.AndroidProjectRule;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.gct.testrecorder.ui.RecordingDialog;
import com.google.gct.testrecorder.util.GenerateTestHelperKt;
import com.intellij.debugger.DebuggerManager;
import com.intellij.debugger.DebuggerManagerEx;
import com.intellij.execution.ExecutionException;
import com.intellij.execution.runners.ExecutionEnvironment;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.progress.EmptyProgressIndicator;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.ui.TestDialogManager;
import com.intellij.psi.PsiDirectory;
import com.intellij.testFramework.ServiceContainerUtil;
import com.intellij.util.ui.UIUtil;
import java.io.File;
import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.JRootPane;
import javax.swing.SwingUtilities;
import org.jetbrains.android.facet.AndroidFacet;
import org.jetbrains.android.sdk.AndroidSdkUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.MockedStatic;

@RunWith(JUnit4.class)
public class TestRecorderDebugProcessListenerTest {

  private static final String DEVICE_SERIAL = "emulator-5554";
  private static final String PACKAGE_NAME = "com.example.app";

  @Rule
  public AndroidProjectRule myProjectRule = AndroidProjectRule.inMemory();

  @Rule
  public TemporaryFolder myTemporaryFolder = new TemporaryFolder();

  private String myPreviousAdbPath;
  private Project myProject;
  private AdbService myAdbService;
  private DebuggerManagerEx myDebuggerManager;
  private IDevice myDevice;
  private RecordingDialog myRecordingDialog;
  private AtomicBoolean myDialogShowing;
  private List<Boolean> myBridgeLookupOnEdt;
  private List<Boolean> myDialogOnEdt;
  private List<String> myDialogMessages;
  private AtomicReference<ListenableFuture<AndroidDebugBridge>> myNextBridgeFuture;
  private AtomicReference<CountDownLatch> myBridgeLookupLatch;
  private AtomicReference<CountDownLatch> myEdtShowingLatch;
  private TestRecorderDebugProcessListener myListener;

  @Before
  public void setUp() throws Exception {
    myPreviousAdbPath = System.getProperty(AndroidSdkUtils.ADB_PATH_PROPERTY);
    File fakeAdb = myTemporaryFolder.newFile("adb");
    System.setProperty(AndroidSdkUtils.ADB_PATH_PROPERTY, fakeAdb.getAbsolutePath());

    myProject = myProjectRule.getProject();
    myBridgeLookupOnEdt = new CopyOnWriteArrayList<>();
    myDialogOnEdt = new CopyOnWriteArrayList<>();
    myDialogMessages = new CopyOnWriteArrayList<>();
    myNextBridgeFuture = new AtomicReference<>(Futures.immediateFuture(null));
    myBridgeLookupLatch = new AtomicReference<>();
    myEdtShowingLatch = new AtomicReference<>();

    myAdbService = mock(AdbService.class);
    when(myAdbService.getDebugBridge(any(Project.class))).thenAnswer(invocation -> recordBridgeLookup());
    when(myAdbService.getDebugBridge(any(File.class))).thenAnswer(invocation -> recordBridgeLookup());
    ServiceContainerUtil.replaceService(
      ApplicationManager.getApplication(), AdbService.class, myAdbService, myProjectRule.getTestRootDisposable());

    myDebuggerManager = mock(DebuggerManagerEx.class);
    ServiceContainerUtil.replaceService(
      myProject, DebuggerManager.class, myDebuggerManager, myProjectRule.getTestRootDisposable());

    myDevice = mock(IDevice.class);
    when(myDevice.getSerialNumber()).thenReturn(DEVICE_SERIAL);

    myDialogShowing = new AtomicBoolean(true);
    myRecordingDialog = mock(RecordingDialog.class);
    when(myRecordingDialog.isShowing()).thenAnswer(invocation -> {
      boolean showing = myDialogShowing.get();
      if (SwingUtilities.isEventDispatchThread()) {
        CountDownLatch latch = myEdtShowingLatch.getAndSet(null);
        if (latch != null) {
          latch.countDown();
        }
      }
      return showing;
    });
    when(myRecordingDialog.getRootPane()).thenReturn(new JRootPane());

    AndroidFacet facet = AndroidFacet.getInstance(myProjectRule.getModule());
    ExecutionEnvironment environment = mock(ExecutionEnvironment.class);
    when(environment.getProject()).thenReturn(myProject);

    myListener = new TestRecorderDebugProcessListener(facet, environment, myDevice, PACKAGE_NAME, true, null, null);
    setRecordingDialog(myListener, myRecordingDialog);
  }

  @After
  public void tearDown() {
    if (myPreviousAdbPath == null) {
      System.clearProperty(AndroidSdkUtils.ADB_PATH_PROPERTY);
    }
    else {
      System.setProperty(AndroidSdkUtils.ADB_PATH_PROPERTY, myPreviousAdbPath);
    }
  }

  @Test
  public void processDetached_whenDeviceConnected_checksBridgeOffEdtAndShowsDialogOnEdt() throws Exception {
    assertThat(SwingUtilities.isEventDispatchThread()).isFalse();
    AndroidDebugBridge bridge = mock(AndroidDebugBridge.class);
    when(bridge.getDevices()).thenReturn(new IDevice[]{myDevice});
    myNextBridgeFuture.set(Futures.immediateFuture(bridge));

    CountDownLatch dialogShown = new CountDownLatch(1);
    TestDialogManager.setTestDialog(message -> {
      myDialogOnEdt.add(SwingUtilities.isEventDispatchThread());
      myDialogMessages.add(message);
      dialogShown.countDown();
      return Messages.OK;
    }, myProjectRule.getTestRootDisposable());

    myListener.processDetached(null, false);

    assertThat(dialogShown.await(5, TimeUnit.SECONDS)).isTrue();
    flushEdt();
    assertThat(myBridgeLookupOnEdt).containsExactly(false);
    assertThat(myDialogOnEdt).containsExactly(true);
    assertThat(myDialogMessages).hasSize(1);
    assertThat(myDialogMessages.get(0)).contains("app stopped");
  }

  @Test
  public void processDetached_whenDeviceDisconnectedAndResumed_reconnectsOffEdtAndAttachesOnEdt() throws Exception {
    assertThat(SwingUtilities.isEventDispatchThread()).isFalse();
    AndroidDebugBridge disconnectedBridge = mock(AndroidDebugBridge.class);
    when(disconnectedBridge.getDevices()).thenReturn(new IDevice[0]);

    List<Boolean> clientLookupOnEdt = new CopyOnWriteArrayList<>();
    Client client = mock(Client.class);
    when(client.getDebuggerListenPort()).thenReturn(8600);
    IDevice reconnectedDevice = mock(IDevice.class);
    when(reconnectedDevice.getSerialNumber()).thenReturn(DEVICE_SERIAL);
    when(reconnectedDevice.getClient(PACKAGE_NAME)).thenAnswer(invocation -> {
      clientLookupOnEdt.add(SwingUtilities.isEventDispatchThread());
      return client;
    });
    AndroidDebugBridge reconnectedBridge = mock(AndroidDebugBridge.class);
    when(reconnectedBridge.getDevices()).thenReturn(new IDevice[]{reconnectedDevice});

    List<Boolean> attachOnEdt = new CopyOnWriteArrayList<>();
    when(myDebuggerManager.attachVirtualMachine(any())).thenAnswer(invocation -> {
      attachOnEdt.add(SwingUtilities.isEventDispatchThread());
      throw new ExecutionException("attach failed");
    });

    myNextBridgeFuture.set(Futures.immediateFuture(disconnectedBridge));

    AtomicInteger promptCount = new AtomicInteger();
    CountDownLatch finished = new CountDownLatch(1);
    TestDialogManager.setTestDialog(message -> {
      myDialogOnEdt.add(SwingUtilities.isEventDispatchThread());
      myDialogMessages.add(message);
      if (promptCount.getAndIncrement() == 0) {
        myNextBridgeFuture.set(Futures.immediateFuture(reconnectedBridge));
        return Messages.YES;
      }
      finished.countDown();
      return Messages.NO;
    }, myProjectRule.getTestRootDisposable());

    myListener.processDetached(null, false);

    assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
    flushEdt();
    assertThat(myBridgeLookupOnEdt).containsExactly(false, false);
    assertThat(clientLookupOnEdt).containsExactly(false);
    assertThat(attachOnEdt).containsExactly(true);
    assertThat(myDialogOnEdt).containsExactly(true, true);
    assertThat(myDialogMessages.get(0)).contains("click Resume");
    assertThat(myDialogMessages.get(1)).contains("Could not reattach the debugger: attach failed");
  }

  @Test
  public void processDetached_whenDialogClosedWhileWaitingForAdb_doesNotShowPrompt() throws Exception {
    SettableFuture<AndroidDebugBridge> pendingBridge = SettableFuture.create();
    myNextBridgeFuture.set(pendingBridge);
    CountDownLatch lookupStarted = new CountDownLatch(1);
    myBridgeLookupLatch.set(lookupStarted);

    CountDownLatch edtChecked = new CountDownLatch(1);
    TestDialogManager.setTestDialog(message -> {
      myDialogMessages.add(message);
      edtChecked.countDown();
      return Messages.NO;
    }, myProjectRule.getTestRootDisposable());

    try {
      myListener.processDetached(null, false);
      assertThat(lookupStarted.await(5, TimeUnit.SECONDS)).isTrue();

      myDialogShowing.set(false);
      myEdtShowingLatch.set(edtChecked);
      AndroidDebugBridge bridge = mock(AndroidDebugBridge.class);
      when(bridge.getDevices()).thenReturn(new IDevice[]{myDevice});
      pendingBridge.set(bridge);

      assertThat(edtChecked.await(5, TimeUnit.SECONDS)).isTrue();
      flushEdt();
      assertThat(myDialogMessages).isEmpty();
    }
    finally {
      pendingBridge.set(null);
    }
  }

  @Test
  public void processDetached_whenDialogNotShowingOrNull_doesNotCheckBridge() throws Exception {
    myDialogShowing.set(false);
    myListener.processDetached(null, false);

    setRecordingDialog(myListener, null);
    myListener.processDetached(null, false);

    Project disposedProject = mock(Project.class);
    when(disposedProject.isDisposed()).thenReturn(true);
    ExecutionEnvironment disposedEnv = mock(ExecutionEnvironment.class);
    when(disposedEnv.getProject()).thenReturn(disposedProject);
    myDialogShowing.set(true);
    TestRecorderDebugProcessListener disposedListener =
      new TestRecorderDebugProcessListener(null, disposedEnv, myDevice, PACKAGE_NAME, true, null, null);
    setRecordingDialog(disposedListener, myRecordingDialog);
    disposedListener.processDetached(null, false);

    flushEdt();
    verify(myAdbService, never()).getDebugBridge(any(Project.class));
    verify(myAdbService, never()).getDebugBridge(any(File.class));
  }

  @Test
  public void processDetached_whenReconnectFailsAndUserStops_retriesThenStops() throws Exception {
    AndroidDebugBridge emptyBridge = mock(AndroidDebugBridge.class);
    when(emptyBridge.getDevices()).thenReturn(new IDevice[0]);
    myNextBridgeFuture.set(Futures.immediateFuture(emptyBridge));

    AtomicInteger promptCount = new AtomicInteger();
    CountDownLatch finished = new CountDownLatch(1);
    TestDialogManager.setTestDialog(message -> {
      myDialogOnEdt.add(SwingUtilities.isEventDispatchThread());
      myDialogMessages.add(message);
      if (promptCount.getAndIncrement() == 0) {
        return Messages.YES;
      }
      finished.countDown();
      return Messages.NO;
    }, myProjectRule.getTestRootDisposable());

    myListener.processDetached(null, false);

    assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
    flushEdt();
    assertThat(myBridgeLookupOnEdt).containsExactly(false, false);
    assertThat(myDialogOnEdt).containsExactly(true, true);
    assertThat(myDialogMessages.get(1)).contains("Could not find the original device to reconnect to!");
  }

  @Test
  public void waitForRecordingAndGenerateTest_whenRoboScriptSaved_generatesNoTest() throws Exception {
    TestRecorderDebugProcessListener listener = createRoboScriptListener();
    when(myRecordingDialog.isOK()).thenReturn(true);

    // If generateTest is called, the real one runs, as in production. For a Robo script it fails: the dialog has no test class name.
    try (MockedStatic<GenerateTestHelperKt> generateTestHelper = mockStatic(GenerateTestHelperKt.class, CALLS_REAL_METHODS)) {
      listener.waitForRecordingAndGenerateTest(new CountDownLatch(0), new EmptyProgressIndicator());

      generateTestHelper.verifyNoInteractions();
    }
  }

  @Test
  public void waitForRecordingAndGenerateTest_whenRoboScriptRecordingCancelled_generatesNoTest() throws Exception {
    TestRecorderDebugProcessListener listener = createRoboScriptListener();
    when(myRecordingDialog.isOK()).thenReturn(false);

    try (MockedStatic<GenerateTestHelperKt> generateTestHelper = mockStatic(GenerateTestHelperKt.class)) {
      listener.waitForRecordingAndGenerateTest(new CountDownLatch(0), new EmptyProgressIndicator());

      generateTestHelper.verifyNoInteractions();
    }
  }

  @Test
  public void waitForRecordingAndGenerateTest_whenEspressoTestAccepted_generatesTestFromDialogInput() throws Exception {
    PsiDirectory testClassParent = mock(PsiDirectory.class);
    ProgressIndicator indicator = new EmptyProgressIndicator();
    when(myRecordingDialog.isOK()).thenReturn(true);
    when(myRecordingDialog.getTestClassName()).thenReturn("MainActivityTest");
    when(myRecordingDialog.getTestClassParent()).thenReturn(testClassParent);
    when(myRecordingDialog.getSelectedLanguage()).thenReturn("Kotlin");

    try (MockedStatic<GenerateTestHelperKt> generateTestHelper = mockStatic(GenerateTestHelperKt.class)) {
      myListener.waitForRecordingAndGenerateTest(new CountDownLatch(0), indicator);

      generateTestHelper.verify(() -> GenerateTestHelperKt.generateTest(
        eq(myProject), eq("MainActivityTest"), eq(testClassParent), eq("Kotlin"), any(), any(), any(), any(), anyBoolean(), eq(indicator)));
    }
  }

  @Test
  public void waitForRecordingAndGenerateTest_whenEspressoRecordingCancelled_generatesNoTest() throws Exception {
    when(myRecordingDialog.isOK()).thenReturn(false);

    try (MockedStatic<GenerateTestHelperKt> generateTestHelper = mockStatic(GenerateTestHelperKt.class)) {
      myListener.waitForRecordingAndGenerateTest(new CountDownLatch(0), new EmptyProgressIndicator());

      generateTestHelper.verifyNoInteractions();
    }
  }

  @Test
  public void waitForRecordingAndGenerateTest_whenTestGenerationFails_reportsFailureToCaller() throws Exception {
    IllegalStateException failure = new IllegalStateException("Could not create the test class");
    when(myRecordingDialog.isOK()).thenReturn(true);

    try (MockedStatic<GenerateTestHelperKt> generateTestHelper = mockStatic(GenerateTestHelperKt.class)) {
      generateTestHelper.when(() -> GenerateTestHelperKt.generateTest(
        any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any())).thenThrow(failure);

      IllegalStateException thrown = assertThrows(
        IllegalStateException.class,
        () -> myListener.waitForRecordingAndGenerateTest(new CountDownLatch(0), new EmptyProgressIndicator()));

      assertThat(thrown).isEqualTo(failure);
    }
  }

  private TestRecorderDebugProcessListener createRoboScriptListener() throws Exception {
    ExecutionEnvironment environment = mock(ExecutionEnvironment.class);
    when(environment.getProject()).thenReturn(myProject);
    TestRecorderDebugProcessListener listener = new TestRecorderDebugProcessListener(
      AndroidFacet.getInstance(myProjectRule.getModule()), environment, myDevice, PACKAGE_NAME, false, null, null);
    setRecordingDialog(listener, myRecordingDialog);
    return listener;
  }

  private ListenableFuture<AndroidDebugBridge> recordBridgeLookup() {
    myBridgeLookupOnEdt.add(SwingUtilities.isEventDispatchThread());
    CountDownLatch latch = myBridgeLookupLatch.getAndSet(null);
    if (latch != null) {
      latch.countDown();
    }
    return myNextBridgeFuture.get();
  }

  private static void setRecordingDialog(TestRecorderDebugProcessListener listener, RecordingDialog dialog) throws Exception {
    Field field = TestRecorderDebugProcessListener.class.getDeclaredField("myRecordingDialog");
    field.setAccessible(true);
    field.set(listener, dialog);
  }

  private static void flushEdt() throws Exception {
    SwingUtilities.invokeAndWait(UIUtil::dispatchAllInvocationEvents);
  }
}
