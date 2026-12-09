package io.github.some_example_name.old.journal

import com.badlogic.gdx.Gdx
import io.github.some_example_name.old.commands.EcoSystemScreenCellsSettings
import io.github.some_example_name.old.commands.EcoSystemScreenGlobalSettings
import io.github.some_example_name.old.commands.GameCommand
import io.github.some_example_name.old.commands.GoBack
import io.github.some_example_name.old.commands.GoEcoSystem
import io.github.some_example_name.old.commands.GoExit
import io.github.some_example_name.old.commands.GoGenomeEditor
import io.github.some_example_name.old.commands.GoCampaign
import io.github.some_example_name.old.commands.GoGenomes
import io.github.some_example_name.old.commands.GoGuide
import io.github.some_example_name.old.commands.GoLevelEditor
import io.github.some_example_name.old.commands.GoTutorial
import io.github.some_example_name.old.commands.GoTutorialContinue
import io.github.some_example_name.old.commands.GoMenu
import io.github.some_example_name.old.commands.GoReplace
import io.github.some_example_name.old.commands.GoSettings
import io.github.some_example_name.old.commands.GoSimulation
import io.github.some_example_name.old.commands.GoSupport
import io.github.some_example_name.old.commands.GoWorldEditor
import io.github.some_example_name.old.commands.PlayerCommand
import io.github.some_example_name.old.editor.system.logic.CtrlY
import io.github.some_example_name.old.editor.system.logic.CtrlZ
import io.github.some_example_name.old.editor.system.logic.DivideDialog
import io.github.some_example_name.old.editor.system.logic.ExportGenome
import io.github.some_example_name.old.editor.system.logic.FlingScreen
import io.github.some_example_name.old.editor.system.logic.GoToEndOfTimeLine
import io.github.some_example_name.old.editor.system.logic.GoToStartOfTimeLine
import io.github.some_example_name.old.editor.system.logic.MutateDialog
import io.github.some_example_name.old.editor.system.logic.NextTickButtonTap
import io.github.some_example_name.old.editor.system.logic.PanScreen
import io.github.some_example_name.old.editor.system.logic.PrevTickButtonTap
import io.github.some_example_name.old.editor.system.logic.SaveGenome
import io.github.some_example_name.old.editor.system.logic.SetNeuralLinkColor
import io.github.some_example_name.old.editor.system.logic.SetNeuralLinking
import io.github.some_example_name.old.editor.system.logic.SetRepeatLastAction
import io.github.some_example_name.old.editor.system.logic.SetShowPhysicalLinks
import io.github.some_example_name.old.editor.system.logic.SetSymmetry
import io.github.some_example_name.old.editor.system.logic.TapScreen
import io.github.some_example_name.old.editor.system.logic.TimeSlider
import io.github.some_example_name.old.editor.system.logic.TryToCancelMutation
import io.github.some_example_name.old.editor.system.logic.TryToChange
import io.github.some_example_name.old.editor.system.logic.TryToDivide
import io.github.some_example_name.old.editor.system.logic.TryToMutate
import io.github.some_example_name.old.editor.system.logic.TryToRemove
import io.github.some_example_name.old.editor.system.logic.TutorialNextStep
import io.github.some_example_name.old.features.guide.GuideIntent
import io.github.some_example_name.old.features.devsupport.SupportIntent
import io.github.some_example_name.old.features.genomes.GenomesIntent
import io.github.some_example_name.old.features.levels.editor.LevelEditorIntent
import io.github.some_example_name.old.features.menu.MenuIntent
import io.github.some_example_name.old.features.settings.SettingsIntent
import io.github.some_example_name.old.features.simulation.SimulationIntent
import io.github.some_example_name.old.features.worldeditor.WorldEditorIntent
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import io.github.some_example_name.old.systems.genomics.genome.GenomeProto
import kotlinx.serialization.serializer
import kotlin.reflect.KClass
import io.github.some_example_name.old.editor.system.logic.SetRenderMode as EditorSetRenderMode
import io.github.some_example_name.old.editor.system.logic.TouchDown as EditorTouchDown
import io.github.some_example_name.old.editor.system.logic.ZoomCamera as EditorZoomCamera

/**
 * Все команды, которые умеет записывать журнал: стабильный номер типа ↔ сериализатор.
 *
 * ПРАВИЛА
 * -------
 *  - Номер типа — это формат файла. Его нельзя менять и нельзя отдавать другой команде,
 *    даже когда старую удалили: иначе старые .bug прочитаются как чужие команды.
 *    Новые команды — только новыми номерами.
 *  - Новая команда обязана попасть сюда. Иначе она выполнится, но в журнал не попадёт,
 *    и повтор по такому журналу разойдётся с игрой. Это ловит тест CommandRegistryTest:
 *    он обходит все наследники каждого семейства команд.
 *
 * Номера разбиты по семействам сотнями — чтобы было видно, откуда команда, и чтобы
 * семейству было куда расти.
 */
@OptIn(ExperimentalSerializationApi::class)
object CommandRegistry {

    class Type<T : GameCommand>(
        val id: Int,
        val kClass: KClass<T>,
        val serializer: KSerializer<T>
    )

    val types: List<Type<*>> = listOf(
        // --- Навигация ---
        t<GoExit>(100),
        t<GoBack>(101),
        t<GoReplace>(102),
        t<GoMenu>(103),
        t<GoWorldEditor>(104),
        t<GoGenomeEditor>(105),
        t<GoSettings>(106),
        t<GoEcoSystem>(107),
        t<GoSupport>(108),
        t<GoSimulation>(109),
        t<EcoSystemScreenGlobalSettings>(110),
        t<EcoSystemScreenCellsSettings>(111),
        t<GoGenomes>(112),
        t<GoGuide>(113),
        t<GoTutorial>(114),
        t<GoTutorialContinue>(117),
        t<GoCampaign>(115),
        t<GoLevelEditor>(116),

        // --- Главное меню ---
        t<MenuIntent.OpenWorldEditor>(200),
        t<MenuIntent.OpenSavedWorld>(201),
        t<MenuIntent.OpenGenomeEditor>(202),
        t<MenuIntent.OpenSettings>(203),
        t<MenuIntent.OpenSupport>(204),
        t<MenuIntent.Exit>(205),
        t<MenuIntent.ImportGenome>(206),
        t<MenuIntent.GenomeImported>(207),
        t<MenuIntent.MapImported>(208),
        t<MenuIntent.OpenGenomes>(209),
        t<MenuIntent.DeleteWorld>(210),
        t<MenuIntent.OpenGuide>(211),
        t<MenuIntent.OpenCampaign>(212),
        // 213 занят: MenuIntent.OpenLevelEditor из PR 38, убран до выхода (редактор уровней
        // открывается со страницы кампании командой GoLevelEditor). Номер не переиспользовать.
        t<MenuIntent.RateGame>(214),
        t<MenuIntent.OpenCommunity>(215),

        // --- Настройки ---
        t<SettingsIntent.SelectTab>(300),
        t<SettingsIntent.SetMusicVolume>(301),
        t<SettingsIntent.SetSoundVolume>(302),
        t<SettingsIntent.SetLanguage>(303),
        t<SettingsIntent.OpenGithub>(304),
        t<SettingsIntent.SetRenderMode>(305),
        t<SettingsIntent.SetShowHints>(306),
        t<SettingsIntent.SetFullscreen>(307),
        t<SettingsIntent.SetShowDebugInfo>(308),
        t<SettingsIntent.OpenGpuSettings>(309),
        t<SettingsIntent.SetAutoSendCrash>(310),
        t<SettingsIntent.SetGpuPhysics>(311),

        // --- Поддержка ---
        t<SupportIntent.CopyAddress>(400),
        t<SupportIntent.OpenLink>(401),

        // --- Редактор мира ---
        t<WorldEditorIntent.NewSeed>(500),
        t<WorldEditorIntent.SetSeed>(501),
        t<WorldEditorIntent.SetDayNight>(502),
        t<WorldEditorIntent.SetSmoothing>(503),
        t<WorldEditorIntent.SetBrushSize>(504),
        t<WorldEditorIntent.SetErasing>(505),
        t<WorldEditorIntent.SetCircleBrush>(506),
        t<WorldEditorIntent.Paint>(507),
        t<WorldEditorIntent.ClearMap>(508),
        t<WorldEditorIntent.SetSettingsOpen>(509),
        t<WorldEditorIntent.SetWorldWidth>(510),
        t<WorldEditorIntent.SetWorldHeight>(511),

        // --- Экран симуляции ---
        t<SimulationIntent.SetPaused>(600),
        t<SimulationIntent.SetPutOrganism>(601),
        t<SimulationIntent.SelectGenome>(602),
        t<SimulationIntent.SetTargetUps>(603),
        t<SimulationIntent.SetMaxSpeed>(604),
        t<SimulationIntent.Restart>(605),
        t<SimulationIntent.SetRenderMode>(606),
        t<SimulationIntent.SetControllerKeysVisible>(607),
        t<SimulationIntent.SetControllerKey>(608),
        t<SimulationIntent.SaveWorld>(609),
        t<SimulationIntent.SetUiVisible>(610),
        t<SimulationIntent.AppPaused>(611),
        t<SimulationIntent.AppResumed>(612),
        t<SimulationIntent.MoveCamera>(613),
        t<SimulationIntent.ZoomCamera>(614),
        t<SimulationIntent.SetTool>(615),
        t<SimulationIntent.UseSavedGenome>(616),
        t<SimulationIntent.SetDebugFilter>(617),
        t<SimulationIntent.SetMicroscopeParameter>(618),
        t<SimulationIntent.ResetMicroscopeSettings>(619),
        t<SimulationIntent.MarkCell>(620),
        t<SimulationIntent.SetShowBoundary>(621),
        t<SimulationIntent.SetShowLinks>(622),
        t<SimulationIntent.SaveWorldFailed>(623),
        t<SimulationIntent.SetFillAreas>(624),
        t<SimulationIntent.TapWorld>(625),
        t<SimulationIntent.SetGenomeColors>(626),
        t<SimulationIntent.SetShowNeuralLinks>(627),
        t<SimulationIntent.TutorialNextStep>(628),

        // --- Касания мира ---
        t<PlayerCommand.TouchDown>(700),
        t<PlayerCommand.Drag>(701),
        t<PlayerCommand.Tap>(702),
        t<PlayerCommand.StopDrag>(703),
        t<PlayerCommand.KillCell>(704),
        t<PlayerCommand.SetStress>(705),
        t<PlayerCommand.SetPhysicsDebug>(706),
        t<PlayerCommand.SetWorldRule>(707),
        t<PlayerCommand.ResetWorldRules>(708),

        // --- Редактор генома ---
        t<PrevTickButtonTap>(800),
        t<NextTickButtonTap>(801),
        t<CtrlZ>(802),
        t<CtrlY>(803),
        t<PanScreen>(804),
        t<FlingScreen>(805),
        t<TapScreen>(806),
        t<TimeSlider>(807),
        t<GoToEndOfTimeLine>(808),
        t<GoToStartOfTimeLine>(809),
        t<EditorTouchDown>(810),
        t<DivideDialog>(811),
        t<MutateDialog>(812),
        t<TryToRemove>(813),
        t<TryToChange>(814),
        t<TryToMutate>(815),
        t<TryToCancelMutation>(816),
        t<TryToDivide>(817),
        t<SetNeuralLinking>(818),
        t<SetRepeatLastAction>(819),
        t<SetNeuralLinkColor>(820),
        t<SetSymmetry>(821),
        t<SetShowPhysicalLinks>(822),
        t<EditorSetRenderMode>(823),
        t<SaveGenome>(824),
        t<ExportGenome>(825),
        t<EditorZoomCamera>(826),
        t<TutorialNextStep>(827),
        t<io.github.some_example_name.old.editor.system.logic.SetEditorDebugFilter>(828),
        t<io.github.some_example_name.old.editor.system.logic.SetEditorShowBoundary>(829),
        t<io.github.some_example_name.old.editor.system.logic.SetEditorShowNeuralLinks>(830),
        t<io.github.some_example_name.old.editor.system.logic.SetEditorGenomeColors>(831),
        t<io.github.some_example_name.old.editor.system.logic.SetEditorShowFinalStage>(832),

        // --- События потока симуляции ---
        t<SessionStarted>(900),
        t<ControllerKeys>(901),
        t<SimRestarted>(902),
        t<StateHashed>(903),
        t<WorldSaveCommitted>(904),
        t<CellLabAdvanced>(905),
        t<CellLabChecked>(906),
        t<WorldStopped>(907),
        t<PhysicsDeviceUsed>(908),

        // --- Экран «Геномы» ---
        t<GenomesIntent.SelectTab>(1000),
        t<GenomesIntent.OpenEditor>(1001),
        t<GenomesIntent.ImportGenome>(1002),
        t<GenomesIntent.GenomeImported>(1003),
        t<GenomesIntent.Delete>(1004),
        t<GenomesIntent.Rename>(1005),
        t<GenomesIntent.Share>(1006),

        // --- Гайд ---
        t<GuideIntent.SelectTab>(1100),
        t<GuideIntent.StartTutorial>(1101),
        t<GuideIntent.SelectFormula>(1102),
        t<GuideIntent.SetCoefficient>(1103),
        t<GuideIntent.SetInput>(1104),
        t<GuideIntent.SetInputCount>(1105),
        t<GuideIntent.SetCombine>(1106),
        t<GuideIntent.OpenCellLab>(1107),
        t<GuideIntent.CloseCellLab>(1108),
        t<CellLabInput>(1109),
        t<GuideIntent.SetPulse>(1110),

        // --- Редактор уровней ---
        t<LevelEditorIntent.SetField>(1200),
        t<LevelEditorIntent.SetScript>(1201),
        t<LevelEditorIntent.SetCellAllowed>(1202),
        t<LevelEditorIntent.PutOrganism>(1203),
        t<LevelEditorIntent.RemoveOrganism>(1204),
        t<LevelEditorIntent.SetMap>(1205),
        t<LevelEditorIntent.LoadLevel>(1206),
        t<LevelEditorIntent.SaveLevel>(1207),
        t<LevelEditorIntent.TestLevel>(1208),
        t<LevelEditorIntent.OpenMapEditor>(1209),
        t<LevelEditorIntent.Exit>(1210),
    )

    private val byClass: Map<KClass<*>, Type<*>> = types.associateBy { it.kClass }
    private val byId: Map<Int, Type<*>> = types.associateBy { it.id }

    init {
        check(byId.size == types.size) { "в реестре команд повторяется номер типа" }
        check(byClass.size == types.size) { "в реестре команд один класс записан дважды" }
    }

    fun isRegistered(kClass: KClass<*>): Boolean = kClass in byClass

    /** Номер типа и тело команды, или null — команды нет в реестре (это ошибка, см. правила). */
    fun encode(command: GameCommand): Pair<Int, ByteArray>? {
        @Suppress("UNCHECKED_CAST")
        val type = byClass[command::class] as Type<GameCommand>? ?: return null
        return type.id to GenomeProto.encodeToByteArray(type.serializer, command)
    }

    /** Команда по номеру типа и телу, или null — тип неизвестен или тело испорчено. */
    fun decode(typeId: Int, payload: ByteArray): GameCommand? {
        val registered = byId[typeId] ?: return null
        // В ранних записях ветки replay-files код 620 означал ошибку сохранения.
        // Первое поле у неё — строка (тег 0x0A), у MarkCell — координата Float (0x0D).
        val type = if (registered.kClass == SimulationIntent.MarkCell::class && payload.firstOrNull() == 0x0A.toByte()) {
            byClass.getValue(SimulationIntent.SaveWorldFailed::class)
        } else registered
        return try {
            GenomeProto.decodeFromByteArray(type.serializer, payload)
        } catch (e: Exception) {
            Gdx.app?.error(TAG, "не удалось прочитать команду типа $typeId", e)
            null
        }
    }

    fun nameOf(typeId: Int): String = byId[typeId]?.kClass?.simpleName ?: "#$typeId"

    private inline fun <reified T : GameCommand> t(id: Int): Type<T> = Type(id, T::class, serializer<T>())

    private const val TAG = "CommandRegistry"
}
