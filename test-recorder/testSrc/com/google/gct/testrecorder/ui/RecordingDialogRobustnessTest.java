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
import static com.google.common.truth.Truth.assertWithMessage;

import com.android.tools.idea.testing.AndroidProjectRule;
import com.google.gct.testrecorder.event.ElementAction;
import com.google.gct.testrecorder.event.ElementDescriptor;
import com.google.gct.testrecorder.event.TestRecorderEvent;
import com.google.gct.testrecorder.util.ActionsCreator;
import com.google.gct.testrecorder.util.ResourceHelper;
import com.google.gct.testrecorder.util.UiAutomatorNodeHelper;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.testFramework.EdtTestUtil;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Supplier;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class RecordingDialogRobustnessTest {

  @Rule
  public AndroidProjectRule myProjectRule = AndroidProjectRule.inMemory();

  @Test
  public void uiAutomatorNodeHelper_handlesNulls() {
    assertThat(UiAutomatorNodeHelper.getRotation(null)).isEqualTo(0);
    assertThat(UiAutomatorNodeHelper.createElementLevelMap(null)).isEmpty();
    assertThat(UiAutomatorNodeHelper.isTextView(null)).isFalse();
    assertThat(UiAutomatorNodeHelper.getClassName(null)).isEqualTo("");
    assertThat(UiAutomatorNodeHelper.getResourceId(null)).isEqualTo("");
    assertThat(UiAutomatorNodeHelper.getText(null)).isEqualTo("");
    assertThat(UiAutomatorNodeHelper.getContentDescription(null)).isEqualTo("");
    assertThat(UiAutomatorNodeHelper.getViewGroupChildPosition(null)).isEqualTo(-1);
    assertThat(UiAutomatorNodeHelper.getAppPackageName(null)).isEqualTo("");
  }

  @Test
  public void uiAutomatorNodeHelper_getAppPackageName_handlesEmptyRoot() {
    com.android.uiautomator.tree.BasicTreeNode root = new com.android.uiautomator.tree.BasicTreeNode();
    assertThat(UiAutomatorNodeHelper.getAppPackageName(root)).isEqualTo("");
  }

  @Test
  public void getJsonForActions_onEdtWithoutWriteIntentLock_matchesExpectedJson() {
    // Regression test for b/567626042: RecordingDialog#doOKAction used to build the Robo script on the EDT without holding a lock.
    Project project = myProjectRule.getProject();
    List<ElementAction> actions = ActionsCreator.createActions(1484950638081L);

    String json = computeOnEdtWithoutLock(() -> RecordingDialog.getJsonForActions(project, actions));

    assertThat(json).isEqualTo(readExpectedJson());
  }

  @Test
  public void getJsonForActions_onEdtWithoutWriteIntentLock_writesClassNameFoundThroughPsi() {
    Project project = myProjectRule.getProject();
    myProjectRule.getFixture().addFileToProject(
      "com/example/outer.java", "package com.example; public class outer { public static class Inner {} }");
    TestRecorderEvent click = new TestRecorderEvent(TestRecorderEvent.VIEW_CLICK, 1484950638081L);
    // The name heuristic treats a lowercase fragment as a package, so only the PSI lookup can tell that "outer" is a class.
    click.addElementDescriptor(new ElementDescriptor("com.example.outer.Inner", -1, -1, -1, "", "", ""));

    String json = computeOnEdtWithoutLock(() -> RecordingDialog.getJsonForActions(project, List.of(click)));

    assertThat(json).contains("\"className\": \"com.example.outer$Inner\"");
  }

  private String readExpectedJson() {
    // As in RecordingDialogTest, drop the trailing empty line and the Windows line terminators.
    return new String(ResourceHelper.readResourceFully(this, "expected.json"), StandardCharsets.UTF_8).trim().replace("\r", "");
  }

  /** Runs {@code supplier} the way a listener of a modeless dialog runs: on the EDT, without the write-intent lock. */
  private static <T> T computeOnEdtWithoutLock(Supplier<T> supplier) {
    return EdtTestUtil.runInEdtAndGet(() -> {
      assertWithMessage("EDT has read access").that(ApplicationManager.getApplication().isReadAccessAllowed()).isFalse();
      return supplier.get();
    }, false);
  }
}
