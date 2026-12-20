package com.anthropic.rattle.ide.rattle.refactoring

import com.anthropic.rattle.ide.RattleBundle
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import java.awt.Dimension
import java.awt.Font
import javax.swing.JComponent
import javax.swing.event.DocumentEvent

/** Dialog for Extract Function: lets the user choose name and visibility while previewing the signature. */
class RattleExtractFunctionDialog(
    project: Project,
    private val plan: ExtractFunctionPlan,
) : DialogWrapper(project, true) {

    private val nameField = JBTextField(plan.defaultName, 24)
    private val visibilityBox = ComboBox(RattleVisibilityKind.entries.toTypedArray()).apply {
        selectedItem = RattleVisibilityKind.PRIVATE
    }
    private val previewArea = JBTextArea(3, 44).apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        font = Font(Font.MONOSPACED, Font.PLAIN, font.size)
        border = JBUI.Borders.empty(6)
    }

    init {
        title = RattleBundle.message("refactoring.extractFunction.title")
        init()
        nameField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = updatePreview()
        })
        visibilityBox.addActionListener { updatePreview() }
        updatePreview()
    }

    override fun createCenterPanel(): JComponent {
        val scroll = JBScrollPane(previewArea).apply {
            preferredSize = Dimension(460, 76)
        }
        return FormBuilder.createFormBuilder()
            .addLabeledComponent(JBLabel(RattleBundle.message("refactoring.extractFunction.name")), nameField, 1, false)
            .addLabeledComponent(JBLabel(RattleBundle.message("refactoring.extractFunction.visibility")), visibilityBox, 1, false)
            .addLabeledComponent(JBLabel(RattleBundle.message("refactoring.signaturePreview")), scroll, 1, true)
            .panel
    }

    override fun getPreferredFocusedComponent(): JComponent = nameField

    override fun doValidate(): ValidationInfo? {
        val name = nameField.text.trim()
        if (!RattleRefactoringUtils.isValidIdentifier(name)) {
            return ValidationInfo(RattleBundle.message("refactoring.invalidIdentifier", name), nameField)
        }
        return null
    }

    fun getConfig(): ExtractFunctionConfig = ExtractFunctionConfig(
        name = nameField.text.trim(),
        visibility = visibilityBox.selectedItem as? RattleVisibilityKind ?: RattleVisibilityKind.PRIVATE,
    )

    private fun updatePreview() {
        val name = nameField.text.trim().ifEmpty { plan.defaultName }
        val vis = visibilityBox.selectedItem as? RattleVisibilityKind ?: RattleVisibilityKind.PRIVATE
        previewArea.text = plan.formatHeaderPreview(name, vis)
    }
}
