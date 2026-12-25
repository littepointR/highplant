// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant.rust

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.openapi.components.service
import com.intellij.psi.PsiElement
import io.highplant.CargoProject
import org.toml.lang.psi.TomlKey
import org.toml.lang.psi.TomlKeySegment
import org.toml.lang.psi.TomlKeyValue
import org.toml.lang.psi.TomlTable

internal class CargoTomlMarker : CargoFeatureMarker() {
  override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? {
    val segment = element.parent as? TomlKeySegment ?: return null
    if (element !== segment.firstChild) return null
    val key = segment.parent as? TomlKey ?: return null
    if (segment !== key.segments.singleOrNull()) return null
    val entry = key.parent as? TomlKeyValue ?: return null
    val section = entry.parent as? TomlTable ?: return null
    if (section.header.key?.segments?.singleOrNull()?.name != "features") return null
    val file = element.containingFile.virtualFile?.takeIf { it.isInLocalFileSystem && it.name == "Cargo.toml" } ?: return null
    val path = file.toNioPath()
    val member = element.project.service<CargoProject>().features.value.forFile(path) ?: return null
    val name = segment.name ?: return null
    if (member.pkg.directory != path.parent || name !in member.pkg.definitions) return null
    return marker(element, member, setOf(name))
  }
}
