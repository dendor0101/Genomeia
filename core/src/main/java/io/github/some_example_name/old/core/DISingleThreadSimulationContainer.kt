package io.github.some_example_name.old.core

import com.badlogic.gdx.utils.Disposable
import io.github.some_example_name.old.cells.base.CellListBuilder
import io.github.some_example_name.old.commands.UserCommandManager
import io.github.some_example_name.old.commands.WorldCommandsManager
import io.github.some_example_name.old.core.DIGameGlobalContainer.worldRenderer
import io.github.some_example_name.old.core.DIGameGlobalContainer.substrateSettings
import io.github.some_example_name.old.entities.CellEntity
import io.github.some_example_name.old.entities.LinkEntity
import io.github.some_example_name.old.entities.NeuralEntity
import io.github.some_example_name.old.entities.TriangleEntity
import io.github.some_example_name.old.entities.NeuralLinkEntity
import io.github.some_example_name.old.entities.OrganEntity
import io.github.some_example_name.old.entities.ParticleEntity
import io.github.some_example_name.old.entities.PheromoneEntity
import io.github.some_example_name.old.entities.SpecialEntity
import io.github.some_example_name.old.entities.SpecialModDataEntity
import io.github.some_example_name.old.entities.SubstancesEntity
import io.github.some_example_name.old.features.worldeditor.WorldTerrainManager
import io.github.some_example_name.old.systems.genomics.CellSystem
import io.github.some_example_name.old.systems.genomics.DivideManager
import io.github.some_example_name.old.systems.genomics.MutateManager
import io.github.some_example_name.old.systems.genomics.NeuralLinkManager
import io.github.some_example_name.old.systems.genomics.OrganManager
import io.github.some_example_name.old.systems.genomics.genome.GenomeManager
import io.github.some_example_name.old.systems.maps.MapSave
import io.github.some_example_name.old.systems.pheromone.PheromonesManager
import io.github.some_example_name.old.systems.physics.CollisionManager
import io.github.some_example_name.old.systems.physics.GridManager
import io.github.some_example_name.old.systems.physics.LinkPhysicsSystem
import io.github.some_example_name.old.physics.bridge.WorldPhysics
import io.github.some_example_name.old.systems.physics.ParticlePhysicsSystem
import io.github.some_example_name.old.systems.render.RenderBufferManager
import io.github.some_example_name.old.systems.render.RenderSystem
import io.github.some_example_name.old.systems.simulation.SimulationData
import io.github.some_example_name.old.systems.simulation.SingleThreadSimulationSystem

object DISingleThreadSimulationContainer : SingleThreadWorld()

/** Separate instances let desktop tools test a body without touching the menu or the player's world. */
open class SingleThreadWorld(size: Int = 48, private val interactive: Boolean = true) : DIContext, Disposable {

    override var gridWidth = size
    override var gridHeight = size

    var gridSize = gridWidth * gridHeight
    override var threadCount = 1
    override var totalChunks = 1
    override var chunkSize = gridSize / totalChunks

    var cellsSettings = substrateSettings.cellsSettings

    override val gridManager = GridManager(
        gridWidth = gridWidth,
        gridHeight = gridHeight,
        diContext = this,
        maxAmountOfParticles = 4
    )
    private val cellListBuilder = CellListBuilder().apply {
        bindToDIContext(this@SingleThreadWorld)
    }
    val cellList = cellListBuilder.instances
    val zygote = cellListBuilder.zygote

    override val organEntity = OrganEntity(
        organStartMaxAmount = 10
    )
    override val simulationData = SimulationData()
    override val particleEntity = ParticleEntity(
        particlesStartMaxAmount = 800,
        gridManager = gridManager
    )
    private val neuralEntity = NeuralEntity(
        neuralStartMaxAmount = 50,
        cellList = cellList
    )
    val specialModDataEntity = SpecialModDataEntity(
        specialModDataStartMaxAmount = 3_300
    )

    override val specialEntity = SpecialEntity(
        cellsStartMaxAmount = 100,
        specialModDataEntity = specialModDataEntity
    )
    override val cellEntity = CellEntity(
        cellsStartMaxAmount = 300,
        particleEntity = particleEntity,
        simulationData = simulationData,
        substrateSettings = substrateSettings,
        cellList = cellList,
        neuralEntity = neuralEntity,
        specialEntity = specialEntity,
        organEntity = organEntity
    )
    override val linkEntity = LinkEntity(
        500,
        cellEntity = cellEntity,
        gridManager = gridManager,
        particleEntity = particleEntity,
        diContext = this,
        organEntity = organEntity
    )
    override val neuralLinkEntity = NeuralLinkEntity(
        150,
        cellEntity = cellEntity
    )

    /** Треугольники тел по аренам организмов, см. TriangleEntity. */
    val triangleEntity = TriangleEntity(20_000)

    init {
        // См. комментарий в DISimulationContainer: organEntity создаётся раньше всех.
        organEntity.bindEntities(cellEntity, particleEntity, linkEntity, neuralLinkEntity, triangleEntity)
    }
    override val pheromoneEntity = PheromoneEntity(
        gridManager = gridManager
    )
    override val substancesEntity = SubstancesEntity(
        startMaxAmount = 50,
        particleEntity = particleEntity,
        substrateSettings = substrateSettings
    )

    override val entityList = listOf(
        organEntity,
        particleEntity,
        neuralEntity,
        specialModDataEntity,
        specialEntity,
        cellEntity,
        linkEntity,
        neuralLinkEntity,
        pheromoneEntity,
        substancesEntity,
        triangleEntity
    )

    override val genomeManager = GenomeManager(
        simulationData = simulationData
    )

    override val organManager = OrganManager(
        organEntity = organEntity,
        genomeManager = genomeManager,
        cellEntity = cellEntity
    )

    val renderBufferManager by lazy {
        RenderBufferManager(
            genomes = genomeManager.genomes,
            simulationData = simulationData,
            cellEntity = cellEntity,
            particleEntity = particleEntity,
            linkEntity = linkEntity,
            cellList = cellList,
            specialEntity = specialEntity,
            pheromoneEntity = pheromoneEntity,
            neuralLinkEntity = neuralLinkEntity
        )
    }

    val renderSystem by lazy {
        RenderSystem(
            worldRenderer = worldRenderer,
            renderBufferManager = renderBufferManager
        )
    }

    val userCommandManager = UserCommandManager(
        organEntity = organEntity,
        cellEntity = cellEntity,
        genomeManager = genomeManager,
        cellList = cellList,
        simulationData = simulationData,
        gridManager = gridManager,
        particleEntity = particleEntity,
        zygote = zygote,
        isEditor = false
    )

    override val worldCommandsManager = WorldCommandsManager(
        gridManager = gridManager,
        organManager = organManager,
        organEntity = organEntity,
        cellEntity = cellEntity,
        linkEntity = linkEntity,
        neuralLinkEntity = neuralLinkEntity,
        particleEntity = particleEntity,
        pheromoneEntity = pheromoneEntity,
        substrateSettings = substrateSettings,
        genomeManager = genomeManager,
        simulationData = simulationData,
        cellList = cellList,
        substancesEntity = substancesEntity,
        specialEntity = specialEntity,
        userCommandManager = userCommandManager,
        diContext = this,
        isEditor = false
    )

    override val pheromonesManager = PheromonesManager(
        pheromoneEntity = pheromoneEntity,
        worldCommandsManager = worldCommandsManager,
        particleEntity = particleEntity,
        cellEntity = cellEntity
    )

    val collisionManager = CollisionManager(
        entity = particleEntity,
        worldCommandsManager = worldCommandsManager,
        linkEntity = linkEntity,
        cellList = cellList,
        cellEntity = cellEntity,
        substancesEntity = substancesEntity
    )

    val particlePhysicsSystem = ParticlePhysicsSystem(
        entity = particleEntity,
        gridManager = gridManager,
        substrateSettings = substrateSettings,
        worldCommandsManager = worldCommandsManager,
        simulationData = simulationData,
        linkEntity = linkEntity,
        cellList = cellList,
        cellEntity = cellEntity,
        substancesEntity = substancesEntity,
        pheromonesManager = pheromonesManager,
        collisionManager = collisionManager
    )

    val divideManager = DivideManager(
        cellEntity = cellEntity,
        worldCommandsManager = worldCommandsManager,
        particleEntity = particleEntity,
        gridManager = gridManager,
        cellList = cellList
    )

    val mutateManager = MutateManager(
        cellEntity = cellEntity,
        linkEntity = linkEntity,
        neuralLinkEntity = neuralLinkEntity,
        worldCommandsManager = worldCommandsManager,
        particleEntity = particleEntity,
        gridManager = gridManager,
        specialEntity = specialEntity,
        organEntity = organEntity
    )

    val cellSystem = CellSystem(
        cellEntity = cellEntity,
        linkEntity = linkEntity,
        organEntity = organEntity,
        genomeManager = genomeManager,
        worldCommandsManager = worldCommandsManager,
        gridManager = gridManager,
        divideManager = divideManager,
        mutateManager = mutateManager,
        threadManager = null
    )

    val linkPhysicsSystem = LinkPhysicsSystem(
        linkEntity = linkEntity,
        substrateSettings = substrateSettings,
        particleEntity = particleEntity,
        cellEntity = cellEntity,
        worldCommandsManager = worldCommandsManager,
        cellSystem = cellSystem,
        simulationData = simulationData,
        diContext = this
    )

    val neuralLinkManager = NeuralLinkManager(
        neuralLinkEntity = neuralLinkEntity,
        cellEntity = cellEntity
    )

    /** Фон меню — физика-библиотека в одном потоке. */
    val worldPhysics = WorldPhysics(
        organEntity = organEntity,
        cellEntity = cellEntity,
        linkEntity = linkEntity,
        particleEntity = particleEntity,
        substancesEntity = substancesEntity,
        gridManager = gridManager,
        pheromonesManager = pheromonesManager,
        worldCommandsManager = worldCommandsManager,
        workers = null
    )

    val worldTerrainManager = WorldTerrainManager(
        particleEntity = particleEntity,
        substancesEntity = substancesEntity
    )

    val simulationSystem by lazy {
        SingleThreadSimulationSystem(
            gridManager = gridManager,
            worldCommandsManager = worldCommandsManager,
            organManager = organManager,
            organEntity = organEntity,
            cellEntity = cellEntity,
            linkEntity = linkEntity,
            neuralLinkEntity = neuralLinkEntity,
            neuralLinkManager = neuralLinkManager,
            particleEntity = particleEntity,
            particlePhysicsSystem = particlePhysicsSystem,
            linkPhysicsSystem = linkPhysicsSystem,
            simulationData = simulationData,
            cellSystem = cellSystem,
            userCommandManager = if (interactive) userCommandManager else null,
            entityList = entityList,
            renderBufferManager = if (interactive) renderBufferManager else null,
            pheromonesManager = pheromonesManager,
            worldPhysics = worldPhysics
        )
    }

    /**
     * Тот же формат, что у миров игрока: готовая сцена фона меню (MenuScene) пишется
     * инструментом MenuSceneBake и грузится при входе в меню. Настроек мира у фона нет.
     */
    val mapSave by lazy {
        MapSave(
            entities = MapSave.namedEntities(
                organEntity, particleEntity, neuralEntity, specialModDataEntity, specialEntity, cellEntity,
                linkEntity, neuralLinkEntity, triangleEntity, pheromoneEntity, substancesEntity
            ),
            cellEntity = cellEntity,
            organEntity = organEntity,
            genomeManager = genomeManager,
            simulationData = simulationData,
            simulationSystem = simulationSystem,
            worldPhysics = worldPhysics,
            worldRules = null,
            diContext = this,
            resizeWorld = { width, height ->
                gridWidth = width
                gridHeight = height
                resizeWorld()
            }
        )
    }

    override fun dispose() {
        simulationSystem.dispose()
    }

    fun resizeWorld() {
        gridSize = gridWidth * gridHeight
        chunkSize = gridSize / totalChunks

        gridManager.resize()
        cellListBuilder.resize()
        worldCommandsManager.resize()
    }
}
