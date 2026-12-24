// Copyright highplant contributors. Licensed under Apache-2.0.
package io.highplant.rust

import com.intellij.openapi.options.colors.AttributesDescriptor
import com.intellij.openapi.options.colors.ColorDescriptor
import com.intellij.openapi.options.colors.ColorSettingsPage
import io.highplant.RustColor
import io.highplant.Text

internal class RustColorSettings : ColorSettingsPage {
  override fun getIcon() = RustFileType.icon
  override fun getDisplayName() = RustFileType.name
  override fun getHighlighter() = RustHighlighter()
  override fun getColorDescriptors() = ColorDescriptor.EMPTY_ARRAY
  override fun getAttributeDescriptors() = RustColor.entries.map {
    AttributesDescriptor(Text.msg("rust.color." + it.name.lowercase()), it.key)
  }.toTypedArray()

  override fun getAdditionalHighlightingTagToDescriptorMap() = RustColor.entries.associate { it.name.lowercase() to it.key }

  override fun getDemoText() = """
    <attribute>#[derive(Debug)]</attribute>
    enum <enum>Mode</enum> { <variant>Idle</variant>, <variant>Run</variant> }
    struct <type>Timer</type><<parameter>T</parameter>> { <field>value</field>: <parameter>T</parameter> }
    trait <trait>Reset</trait> { fn <function>reset</function>(&mut self); }
    const <constant>HZ</constant>: <type>u32</type> = 1_000;
    <inactive>#[cfg(feature = "logging")]
    fn log_event() {}</inactive>

    fn <function>start</function><<lifetime>'a</lifetime>>(timer: &<lifetime>'a</lifetime> mut <type>Timer</type><<type>u32</type>>) {
        let mut <mutable>mode</mutable> = <enum>Mode</enum>::<variant>Idle</variant>;
        timer.<field>value</field> = <constant>HZ</constant>;
        <mutable>mode</mutable> = <enum>Mode</enum>::<variant>Run</variant>;
        <macro>println!</macro>("{mode:?}");
    }
  """.trimIndent()
}
