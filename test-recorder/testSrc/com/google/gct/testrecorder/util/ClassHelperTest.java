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
package com.google.gct.testrecorder.util;

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;

import com.android.tools.idea.testing.AndroidProjectRule;
import com.intellij.openapi.application.Application;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.application.WriteAction;
import com.intellij.openapi.project.Project;
import com.intellij.testFramework.DumbModeTestUtils;
import com.intellij.testFramework.EdtTestUtil;
import java.util.function.Supplier;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class ClassHelperTest {
  // The name heuristic treats a lowercase fragment as a package, so only the PSI lookup can tell that "outer" is a class.
  private static final String NESTED_CLASS = "com.example.outer.Inner";
  private static final String NAME_FROM_PSI = "com.example.outer$Inner";
  private static final String NAME_FROM_HEURISTIC = "com.example.outer.Inner";

  @Rule
  public AndroidProjectRule myProjectRule = AndroidProjectRule.inMemory();

  private Project myProject;

  @Before
  public void setUp() {
    myProject = myProjectRule.getProject();
    myProjectRule.getFixture().addFileToProject(
      "com/example/outer.java", "package com.example; public class outer { public static class Inner {} }");
  }

  @Test
  public void getInternalName_onEdtWithoutWriteIntentLock_resolvesClassThroughPsi() {
    // Regression test for b/567626042.
    String internalName = computeOnEdtWithoutLock(() -> ClassHelper.getInternalName(myProject, NESTED_CLASS));

    assertThat(internalName).isEqualTo(NAME_FROM_PSI);
  }

  @Test
  public void getInternalName_onBackgroundThreadWithoutReadAction_resolvesClassThroughPsi() {
    Application application = ApplicationManager.getApplication();
    assertWithMessage("test runs on the EDT").that(application.isDispatchThread()).isFalse();
    assertWithMessage("test thread has read access").that(application.isReadAccessAllowed()).isFalse();

    String internalName = ClassHelper.getInternalName(myProject, NESTED_CLASS);

    assertThat(internalName).isEqualTo(NAME_FROM_PSI);
  }

  @Test
  public void getInternalName_insideReadAction_resolvesClassThroughPsi() {
    String internalName = ReadAction.computeBlocking(() -> ClassHelper.getInternalName(myProject, NESTED_CLASS));

    assertThat(internalName).isEqualTo(NAME_FROM_PSI);
  }

  @Test
  public void getInternalName_insideWriteAction_resolvesClassThroughPsi() {
    // The Espresso test generator resolves class names while it holds the write lock.
    String internalName = WriteAction.computeAndWait(() -> ClassHelper.getInternalName(myProject, NESTED_CLASS));

    assertThat(internalName).isEqualTo(NAME_FROM_PSI);
  }

  @Test
  public void getInternalName_unknownClass_usesNameHeuristic() {
    String internalName = computeOnEdtWithoutLock(() -> ClassHelper.getInternalName(myProject, "com.example.Missing.Inner"));

    assertThat(internalName).isEqualTo("com.example.Missing$Inner");
  }

  @Test
  public void getInternalName_inDumbMode_usesNameHeuristic() {
    String internalName = DumbModeTestUtils.computeInDumbModeSynchronously(
      myProject, () -> computeOnEdtWithoutLock(() -> ClassHelper.getInternalName(myProject, NESTED_CLASS)));

    assertThat(internalName).isEqualTo(NAME_FROM_HEURISTIC);
  }

  /** Runs {@code supplier} the way a listener of a modeless dialog runs: on the EDT, without the write-intent lock. */
  private static <T> T computeOnEdtWithoutLock(Supplier<T> supplier) {
    return EdtTestUtil.runInEdtAndGet(() -> {
      assertWithMessage("EDT has read access").that(ApplicationManager.getApplication().isReadAccessAllowed()).isFalse();
      return supplier.get();
    }, false);
  }
}
