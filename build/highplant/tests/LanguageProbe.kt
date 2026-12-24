// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant.tests

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorOpenRequest
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiTreeUtil
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

class LanguageProbe : ProjectActivity {
  override suspend fun execute(project: Project) {
    val root = Path.of(System.getProperty("highplant.test.project"))
    if (project.basePath?.let { Path.of(it) } != root) return
    val result = Path.of(System.getProperty("highplant.test.output"))
    try {
      val source = root.resolve(System.getProperty("highplant.test.source"))
      val file = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(source))
      FileEditorManager.getInstance(project).openFile(file, FileEditorOpenRequest.withFocus(true))
      val expected = System.getProperty("highplant.edition")
      withTimeout(360_000) {
        while (true) {
          val resolved = smartReadAction(project) {
            val parsed = requireNotNull(PsiManager.getInstance(project).findFile(file))
            check(parsed.language.id.equals(expected, ignoreCase = true)) { "Found " + parsed.language.id }
            PsiTreeUtil.findChildOfType(parsed, PsiErrorElement::class.java)?.let { error(it.errorDescription) }
            val name = "answer"
            val text = parsed.text
            val ref = parsed.findReferenceAt(text.lastIndexOf(name))
            val target = ref?.resolve()
            target != null && target.containingFile == parsed && target.textRange.contains(text.indexOf(name))
          }
          if (resolved) break
          delay(500)
        }
      }
      Files.writeString(result, "Opened and resolved a local variable in " + file.name + "\nSUCCESS\n")
      val app = ApplicationManager.getApplication()
      app.invokeLater { app.exit(false, true, false) }
    }
    catch (error: Throwable) {
      Files.writeString(result, "FAILURE " + error.stackTraceToString())
      throw error
    }
  }
}
