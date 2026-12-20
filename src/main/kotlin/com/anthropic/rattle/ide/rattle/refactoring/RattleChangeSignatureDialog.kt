package com.anthropic.rattle.ide.rattle.refactoring

import com.anthropic.rattle.ide.RattleBundle
import com.anthropic.rattle.ide.rattle.psi.RattleFnItem
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.refactoring.ui.RefactoringDialog
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.TableView
import com.intellij.util.ui.ColumnInfo
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.ListTableModel
import java.awt.Dimension
import java.awt.Font
import javax.swing.JComponent
import javax.swing.event.DocumentEvent

/**
 * Dialog for Refactor -> Change Signature (`Cmd+F6` / `Ctrl+F6`) on Rattle functions and methods.
 *
 * Allows editing visibility, function name, return type, and parameters (add, remove, reorder, rename,
 * retype, and default call-site value) with live signature preview and validation.
 */
class RattleChangeSignatureDialog(
    project: Project,
    private val fn: RattleFnItem,
) : RefactoringDialog(project, true) {

    private val initial = RattleChangeSignatureConfig.fromFn(fn)
    private val visibilityBox = ComboBox(RattleVisibilityKind.entries.toTypedArray()).apply {
        selectedItem = initial.visibility
        isEnabled = initial.isVisibilityEditable
    }
    private val nameField = JBTextField(initial.newName, 24)
    private val returnTypeField = JBTextField(initial.returnType, 24)
    private val tableModel = ListTableModel<RattleParameterInfo>(
        arrayOf(
            object : ColumnInfo<RattleParameterInfo, String>(RattleBundle.message("refactoring.changeSignature.col.name")) {
                override fun valueOf(item: RattleParameterInfo): String = item.name
                override fun isCellEditable(item: RattleParameterInfo): Boolean = true
                override fun setValue(item: RattleParameterInfo, value: String) {
                    item.name = value.trim()
                    onChange()
                }
            },
            object : ColumnInfo<RattleParameterInfo, String>(RattleBundle.message("refactoring.changeSignature.col.type")) {
                override fun valueOf(item: RattleParameterInfo): String = item.typeText
                override fun isCellEditable(item: RattleParameterInfo): Boolean = true
                override fun setValue(item: RattleParameterInfo, value: String) {
                    item.typeText = value.trim()
                    onChange()
                }
            },
            object : ColumnInfo<RattleParameterInfo, String>(RattleBundle.message("refactoring.changeSignature.col.default")) {
                override fun valueOf(item: RattleParameterInfo): String = item.defaultValue
                override fun isCellEditable(item: RattleParameterInfo): Boolean = item.isNew
                override fun setValue(item: RattleParameterInfo, value: String) {
                    item.defaultValue = value.trim()
                    onChange()
                }
            },
        ),
        initial.parameters.map { it.copy() }.toMutableList(),
    )
    private val parametersTable = TableView(tableModel).apply {
        preferredScrollableViewportSize = Dimension(520, 140)
    }
    private val previewArea = JBTextArea(3, 48).apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        font = Font(Font.MONOSPACED, Font.PLAIN, font.size)
        border = JBUI.Borders.empty(6)
    }

    init {
        title = RattleBundle.message("refactoring.changeSignature.title")
        init()
        val listener = object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = onChange()
        }
        nameField.document.addDocumentListener(listener)
        returnTypeField.document.addDocumentListener(listener)
        visibilityBox.addActionListener { onChange() }
        tableModel.addTableModelListener { onChange() }
        onChange()
    }

    override fun createCenterPanel(): JComponent {
        val paramsPanel = ToolbarDecorator.createDecorator(parametersTable)
            .setAddAction {
                stopCellEditing()
                val existingNames = tableModel.items.map { it.name }.toSet()
                val newName = RattleRefactoringUtils.uniqueName("arg", existingNames)
                tableModel.addRow(RattleParameterInfo(newName, "i32", oldIndex = -1, defaultValue = "0"))
                val row = tableModel.rowCount - 1
                parametersTable.selectionModel.setSelectionInterval(row, row)
                onChange()
            }
            .setRemoveAction {
                stopCellEditing()
                val row = parametersTable.selectedRow
                if (row in 0 until tableModel.rowCount) {
                    tableModel.removeRow(row)
                    onChange()
                }
            }
            .setMoveUpAction {
                stopCellEditing()
                val row = parametersTable.selectedRow
                if (row > 0) {
                    tableModel.exchangeRows(row, row - 1)
                    parametersTable.selectionModel.setSelectionInterval(row - 1, row - 1)
                    onChange()
                }
            }
            .setMoveDownAction {
                stopCellEditing()
                val row = parametersTable.selectedRow
                if (row in 0 until tableModel.rowCount - 1) {
                    tableModel.exchangeRows(row, row + 1)
                    parametersTable.selectionModel.setSelectionInterval(row + 1, row + 1)
                    onChange()
                }
            }
            .createPanel()

        val previewScroll = JBScrollPane(previewArea).apply {
            preferredSize = Dimension(520, 76)
        }

        val form = FormBuilder.createFormBuilder()
        if (initial.isVisibilityEditable) {
            form.addLabeledComponent(JBLabel(RattleBundle.message("refactoring.changeSignature.visibility")), visibilityBox, 1, false)
        }
        return form
            .addLabeledComponent(JBLabel(RattleBundle.message("refactoring.changeSignature.name")), nameField, 1, false)
            .addLabeledComponent(JBLabel(RattleBundle.message("refactoring.changeSignature.returnType")), returnTypeField, 1, false)
            .addLabeledComponentFillVertically(RattleBundle.message("refactoring.changeSignature.parameters"), paramsPanel)
            .addLabeledComponent(JBLabel(RattleBundle.message("refactoring.signaturePreview")), previewScroll, 1, true)
            .panel
    }

    override fun getPreferredFocusedComponent(): JComponent = nameField

    override fun canRun() {
        stopCellEditing()
        val cfg = buildConfig()
        if (!RattleRefactoringUtils.isValidIdentifier(cfg.newName)) {
            throw ConfigurationException(RattleBundle.message("refactoring.invalidIdentifier", cfg.newName))
        }
        val seenNames = HashSet<String>()
        for (p in cfg.parameters) {
            val isUnchangedComplexPat = p.oldIndex >= 0 && p.rawPatText != null && p.name == p.rawPatText
            if (!isUnchangedComplexPat && p.name != "_" && !RattleRefactoringUtils.isValidIdentifier(p.name)) {
                throw ConfigurationException(RattleBundle.message("refactoring.changeSignature.invalidParamName", p.name))
            }
            if (p.typeText.isBlank()) {
                throw ConfigurationException(RattleBundle.message("refactoring.changeSignature.emptyParamType", p.name))
            }
            if (p.name != "_" && !isUnchangedComplexPat && !seenNames.add(p.name)) {
                throw ConfigurationException(RattleBundle.message("refactoring.changeSignature.duplicateParam", p.name))
            }
        }
    }

    override fun doAction() {
        stopCellEditing()
        invokeRefactoring(RattleChangeSignatureProcessor(myProject, buildConfig()))
    }

    private fun stopCellEditing() {
        if (parametersTable.isEditing) {
            parametersTable.cellEditor?.stopCellEditing()
        }
    }

    private fun buildConfig(): RattleChangeSignatureConfig = RattleChangeSignatureConfig(
        fn = fn,
        newName = nameField.text.trim(),
        visibility = visibilityBox.selectedItem as? RattleVisibilityKind ?: initial.visibility,
        parameters = tableModel.items.map { it.copy() },
        returnType = returnTypeField.text.trim(),
        isVisibilityEditable = initial.isVisibilityEditable,
    )

    private fun onChange() {
        previewArea.text = buildConfig().formatPreview()
        validateButtons()
    }
}
