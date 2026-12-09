package io.github.some_example_name.old.features.editor

import io.github.some_example_name.old.editor.tutorial.TutorialSkill
import io.github.some_example_name.old.editor.tutorial.TutorialTargets
import io.github.some_example_name.old.core.ui.hint
import com.badlogic.gdx.Application
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.scenes.scene2d.Action
import com.badlogic.gdx.scenes.scene2d.actions.Actions
import com.kotcrab.vis.ui.widget.VisDialog
import com.kotcrab.vis.ui.widget.VisTable
import com.kotcrab.vis.ui.widget.VisTextButton
import com.kotcrab.vis.ui.widget.VisTextField
import io.github.some_example_name.old.core.DIGameGlobalContainer.bundle
import io.github.some_example_name.old.core.GameFilePaths
import io.github.some_example_name.old.core.GameFiles
import io.github.some_example_name.old.core.DIGameGlobalContainer.game
import io.github.some_example_name.old.core.ui.setupTitleSize
import io.github.some_example_name.old.core.ui.dp
import io.github.some_example_name.old.core.ui.globalVisTable
import io.github.some_example_name.old.core.ui.visLabel
import io.github.some_example_name.old.core.ui.visTable
import io.github.some_example_name.old.core.ui.visTextButton
import io.github.some_example_name.old.core.ui.visTextField
import io.github.some_example_name.old.core.ui.ConfirmDialog

/**
 * Сохранение генома. Только вёрстка: сама запись в файл (с запеканием раскладки) — команда
 * редактора, её отдают колбэки. Имя в поле — черновик, в команду уходит то, что в поле
 * на момент нажатия.
 *
 * ЧУЖОЙ ГЕНОМ НЕ ЗАТИРАЕТСЯ МОЛЧА (09.12, отчёт игрока из веба: «the gnome file wont stay wen creating a new genome» —
 * каждый новый геном назывался «User genome» и при сохранении затирал прежний). Свой файл ([savedFileName]: открытый
 * в редакторе или уже сохранённый из него) перезаписывается как обычно. Если же предложенное имя занято другим
 * геномом, поле сразу предлагает свободное («User genome (2)»), а если игрок сам вписал занятое имя — вопрос, как у
 * сохранения мира. Решение принимается до команды: в журнал идёт SaveGenome уже с выбранным именем.
 */
//TODO перейти на compose стиль
class SaveGenomeDialog(
    val genomeName: String,
    /** Свой файл генома (см. EditorSimulationSystem.savedFileName); null — своего файла ещё нет. */
    val savedFileName: String?,
    val onSave: (name: String) -> Unit,
    val onSaveAndTest: (name: String) -> Unit,
    /** Android: сохранить и отдать файл системе. */
    val onSaveAndExport: (name: String) -> Unit,
    val onGoMenu: () -> Unit,
    /** Подпись кнопки выхода без сохранения: «Меню», а из мира — «Назад в мир». */
    val goMenuLabel: String,
    val isGoToMenu: Boolean
) : VisDialog(bundle.get("button.saveGenome")) {

    override fun getPrefWidth() = minOf(super.getPrefWidth(), Gdx.graphics.width - 8.dp())
    override fun getPrefHeight() = minOf(super.getPrefHeight(), Gdx.graphics.height - 8.dp())

    private val textures = mutableListOf<Texture>()

    fun VisTable.compose() {
        var genomeNameField: VisTextField? = null
        var saveToFileAndTestButton: VisTextButton? = null
        var saveToFileButton: VisTextButton? = null
        var exportButton: VisTextButton? = null
        var shareButton: VisTextButton? = null
        // Сохранение обучение показывает на шаге «Франкенштейн»: до него кнопки сохранения серые, остаётся только выход
        // в меню без сохранения (TutorialGate.kt). Иначе «Сохранить и протестировать» ушло бы в мир без генома.
        val saveLocked = !tutorialAllows(TutorialSkill.SAVE)

        // ИМЯ, КОТОРОЕ НЕ СТАНЕТ ФАЙЛОМ, НЕ СОХРАНЯЕТСЯ. Игрок назвал геном «???», и сохранение роняло игру: имя файла
        // проверяет GameFilePaths и бросает исключение (так и надо для имён из журнала повтора), а диалог его не ловил
        // (отчёт e76c18c23bc3, 07.12.2026). Запрещённые знаки поле не принимает вовсе, а то, что фильтром не поймать
        // (точка или пробел в конце, CON и подобные), гасит кнопки — по той же проверке, что у файла.
        fun updateButtons(text: String) {
            val isDisabled = !GameFiles.isValidGenomeName(text) || saveLocked
            saveToFileButton?.isDisabled = isDisabled
            saveToFileAndTestButton?.isDisabled = isDisabled
            exportButton?.isDisabled = isDisabled
            shareButton?.isDisabled = isDisabled
        }

        // Свой файл — молча, чужой занятый — только после вопроса (см. описание класса). Свой меняется и здесь, а не
        // только в редакторе: команда SaveGenome применится позже, а окно «Сохранить» остаётся открытым.
        var ownFile = savedFileName
        fun guarded(name: String, action: () -> Unit) {
            if (name == ownFile || !GameFiles.genomeExists(name)) {
                ownFile = name
                action()
                return
            }
            ConfirmDialog(
                title = bundle.get("button.saveGenome"),
                message = bundle.format("label.overwriteGenome", name),
                confirm = bundle.get("button.overwrite"),
                cancel = bundle.get("button.otherName"),
                onConfirm = {
                    ownFile = name
                    action()
                },
                onCancel = { genomeNameField?.let { field -> stage?.keyboardFocus = field; field.selectAll() } }
            ).show(stage)
        }

        visTable ( {growX().expandX()}) {
            visLabel(bundle.get("button.name")) {
                pad(8.dp())
            }.hint(bundle.get("editor.hint.genomeName"))

            genomeNameField = visTextField(
                // Предложенное имя занято чужим геномом (у нового генома — всегда «User genome») — свободное.
                text = if (genomeName != savedFileName && GameFiles.genomeExists(genomeName)) {
                    GameFiles.uniqueGenomeName(genomeName)
                } else genomeName,
                textFieldFilter = { _, c -> !GameFilePaths.isForbiddenChar(c) },
                onTextChange = ::updateButtons,
            ) {
                growX().expandX()
            }.hint(bundle.get("editor.hint.genomeName")).also { it?.name = TutorialTargets.SAVE_NAME }
        }
        row()

        // Все действия — одной колонкой во всю ширину окна. Раньше каждая кнопка жила в своей
        // таблице и была шириной в свою подпись: столбик кнопок трёх разных ширин
        // (проверка вёрстки 28.11).
        visTable({ growX().expandX() }) {
            defaults().growX().padTop(4.dp())
            saveToFileAndTestButton = visTextButton(bundle.get("button.saveAndTest"), onClick = {
                val name = genomeNameField?.text ?: throw Exception("genomeNameField is null")
                guarded(name) {
                    onSaveAndTest.invoke(name)
                    fadeOut()
                }
            }).hint(bundle.get("editor.hint.saveAndTest")).also { it.name = TutorialTargets.SAVE_TEST }
            row()
            saveToFileButton = visTextButton(bundle.get("button.saveToFile"), onClick = {
                val name = genomeNameField?.text ?: throw Exception("genomeNameField is null")
                guarded(name) { onSave.invoke(name) }
            }).hint(bundle.get("editor.hint.saveToFile")).also { it.name = TutorialTargets.SAVE_FILE }
            if (isGoToMenu) {
                row()
                visTextButton(goMenuLabel, onClick = {
                    onGoMenu.invoke()
                }).hint(bundle.get("editor.hint.menuWithoutSaving"))
            }
            if (Gdx.app.type == Application.ApplicationType.Android) {
                row()
                exportButton = visTextButton(bundle.get("button.saveAndExport"), onClick = {
                    val name = genomeNameField?.text ?: throw Exception("genomeNameField is null")
                    guarded(name) { onSaveAndExport.invoke(name) }
                }).hint(bundle.get("editor.hint.saveAndExport"))
            }

            row()
            val share = visTextButton(bundle.get("button.shareGenome"), onClick = {
                val name = genomeNameField?.text ?: throw Exception("genomeNameField is null")
                // Пока выгрузки на сервер нет, кнопка только сохраняет.
                guarded(name) { onSave.invoke(name) }

//                // Загружаем на сервер
//                val genomeFile = Gdx.files.local("genomes/$name.genome")
//
//                CoroutineScope(Dispatchers.IO).launch {
//                    try {
//                        ApiClient.uploadFile(genomeFile.file())   // .file() → java.io.File
//                        Gdx.app.postRunnable {
//                            // Здесь можно показать уведомление "Успешно отправлено"
//                            println("Genome \"$name\" успешно загружен на сервер")
//                        }
//                    } catch (e: Exception) {
//                        e.printStackTrace()
//                        Gdx.app.postRunnable {
//                            // Здесь можно показать диалог с ошибкой
//                            println("Ошибка загрузки: ${e.message}")
//                        }
//                    }
//                }
            })
            shareButton = share
            if (saveLocked) share.setTutorialLocked(true)
        }
        row()

        updateButtons(genomeNameField?.text ?: "")
        if (saveLocked) listOfNotNull(saveToFileButton, saveToFileAndTestButton, exportButton).forEach { it.setTutorialLocked(true) }
    }

    init {
        setupTitleSize(game)

        isModal = true
        isMovable = true

        val rootTable = globalVisTable { compose() }

        val scroll = com.badlogic.gdx.scenes.scene2d.ui.ScrollPane(rootTable)
        scroll.setScrollingDisabled(true, false)
        contentTable.add(scroll).minSize(0f).grow()

        closeOnEscape()

        pack()
        setSize(minOf(width, Gdx.graphics.width - 8.dp()), minOf(height, Gdx.graphics.height - 8.dp()))
        centerWindow()
    }

    override fun hide(action: Action?) {
        super.hide(action)
        addAction(
            Actions.sequence(
            Actions.delay(0.3f),
            Actions.run { textures.forEach { it.dispose() }; textures.clear() }
        ))
    }
}
