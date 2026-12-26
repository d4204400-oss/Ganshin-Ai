package com.amgai.devengine

import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FunctionalPrototypeGeneratorTest {
    @Test
    fun generatesIndependentNavigablePrototypeFromFunctionalSpec() {
        val workspace = Files.createTempDirectory("amgai-prototype").toFile()
        val engine = AutonomousDevEngine(workspace)
        val spec = FunctionalAppSpec(
            projectName = "RebuiltCatalog",
            packageName = "com.amgai.rebuilt.catalog",
            appTitle = "تطبيق مستقل",
            screens = listOf(
                FunctionalScreenSpec("a".repeat(64), "الرئيسية", "موجز المحتوى", listOf("بحث", "عناصر"), listOf(FunctionalControlSpec("BUTTON", "بحث"), FunctionalControlSpec("INPUT_FIELD", "Search..."), FunctionalControlSpec("INPUT_FIELD", "اسم العنصر"), FunctionalControlSpec("CHECKBOX", "تذكرني"), FunctionalControlSpec("SWITCH", "Enable notifications"), FunctionalControlSpec("SELECT_FIELD", "Choose an option"), FunctionalControlSpec("LIST_ITEM", "Visible row"), FunctionalControlSpec("MULTILINE_INPUT", "Write a comment"), FunctionalControlSpec("RADIO_OPTION", "Radio button: Option A"), FunctionalControlSpec("RADIO_OPTION", "Radio button: Option B"), FunctionalControlSpec("DATE_FIELD", "Select date"))),
                FunctionalScreenSpec("b".repeat(64), "الإعدادات", "التفضيلات", listOf("اللغة"))
            ),
            transitions = listOf(
                FunctionalTransitionSpec("a".repeat(64), "b".repeat(64), 3)
            )
        )

        val generated = FunctionalPrototypeGenerator(engine).generate(spec)
        val source = generated.filesCreated.first {
            it.name == "MainActivity.java" && it.readText().contains("findScreen")
        }.readText()

        assertTrue(generated.rootDir.isDirectory)
        assertTrue(source.contains("الرئيسية"))
        assertTrue(source.contains("الإعدادات"))
        assertTrue(source.contains("showScreen(destination)"))
        assertTrue(source.contains("new Control(\"BUTTON\", \"بحث\")"))
        assertTrue(source.contains("Toast.makeText"))
        assertTrue(source.contains("وظيفته الأصلية غير مؤكدة"))
        assertTrue(source.contains("setHint(control.label)"))
        assertTrue(source.contains("boolean multiline = \"MULTILINE_INPUT\".equals(control.kind);"))
        assertTrue(source.contains("field.setSingleLine(!multiline);"))
        assertTrue(source.contains("field.setMinLines(3);"))
        assertTrue(source.contains("field.setGravity(android.view.Gravity.TOP);"))
        assertTrue(source.contains("new android.widget.RadioGroup(this)"))
        assertTrue(source.contains("new android.widget.RadioButton(this)"))
        assertTrue(source.contains("radioOptions.addView(option)"))
        assertTrue(source.contains("selectedRadioOption = checked instanceof android.widget.RadioButton"))
        assertTrue(source.contains("if (!selectedRadioOption.isEmpty())"))
        assertTrue(source.contains("lastInput = null;"))
        assertTrue(source.contains("private android.widget.EditText lastInput"))
        assertTrue(source.contains("inputFields.add(field)"))
        assertTrue(source.contains("new CheckBox(this)"))
        assertTrue(source.contains("checkBoxes.add(checkBox)"))
        assertTrue(source.contains("checkBox.isChecked()"))
        assertTrue(source.contains("checkBox.setChecked(false)"))
        assertTrue(source.contains("new Switch(this)"))
        assertTrue(source.contains("switches.add(toggle)"))
        assertTrue(source.contains("switches.clear()"))
        assertTrue(source.contains("toggle.isChecked()"))
        assertTrue(source.contains("selectedListItem = control.label;"))
        assertTrue(source.contains("تم اختيار العنصر المرئي: "))
        assertTrue(source.contains("if (!selectedListItem.isEmpty())"))
        assertTrue(source.contains("new android.app.DatePickerDialog(this"))
        assertTrue(source.contains("selectedDates.add(selected)"))
        assertTrue(source.contains("for (String date : selectedDates)"))
        assertTrue(source.contains("new Spinner(this)"))
        assertTrue(source.contains("selectors.add(selector)"))
        assertTrue(source.contains("selectors.clear()"))
        assertTrue(source.contains("selector.getSelectedItemPosition() > 0"))
        assertTrue(source.contains("خيار 1"))
        assertTrue(source.contains("private String readInputValues()"))
        assertTrue(source.contains("for (android.widget.EditText field : inputFields) field.setText(\"\");"))
        assertTrue(source.contains("field.getText().toString().trim()"))
        assertTrue(source.contains("نموذج مستقل — "))
        assertTrue(source.contains("Toast.LENGTH_LONG"))
        assertTrue(source.contains("getSharedPreferences(\"amgai_prototype_data\", MODE_PRIVATE)"))
        assertTrue(source.contains("savedItems.add(entered)"))
        assertTrue(source.contains("renderLocalItems(entered)"))
        assertTrue(source.contains("بيانات النموذج المحلي"))
        assertTrue(source.contains("serialized.append((char) 10)"))
        assertTrue(source.contains("item.replace(String.valueOf((char) 10), \" \")"))
        assertTrue(source.contains("edit.setText(") && source.contains("تعديل"));
        assertTrue(source.contains("showEditDialog(selectedIndex, query)"));
        assertTrue(source.contains("private void showEditDialog(int itemIndex, String query)"));
        assertTrue(source.contains("savedItems.set(itemIndex, updated)"));
        assertTrue(source.contains("setPositiveButton(") && source.contains("حفظ"));
        assertTrue(source.contains("setNegativeButton(") && source.contains("إلغاء"));
        assertTrue(source.contains("savedItems.remove(selectedIndex)"));
        assertFalse(source.contains("savedItems.remove(itemToRemove)"));
        assertTrue(source.contains("remove.setText(\"حذف\")"))
        assertTrue(source.contains("savedItems.remove(selectedIndex)"))
        assertTrue(source.contains("persistSavedItems();"))
        assertTrue(source.contains("private void persistSavedItems()"))
        assertFalse(source.contains("original.package"))
        workspace.deleteRecursively()
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsTransitionToUnknownScreen() {
        val workspace = Files.createTempDirectory("amgai-prototype-invalid").toFile()
        val engine = AutonomousDevEngine(workspace)
        val spec = FunctionalAppSpec(
            projectName = "Invalid",
            packageName = "com.amgai.invalid",
            appTitle = "Invalid",
            screens = listOf(FunctionalScreenSpec("a".repeat(64), "Home", "Home")),
            transitions = listOf(FunctionalTransitionSpec("a".repeat(64), "b".repeat(64)))
        )
        FunctionalPrototypeGenerator(engine).generate(spec)
    }
}
