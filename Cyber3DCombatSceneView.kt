package com.example.game

import android.opengl.Matrix
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import com.example.data.model.CharacterId
import com.example.data.model.BrPhase
import com.example.data.model.GameCatalog
import com.example.data.model.GraphicsQuality
import com.example.data.model.MapId
import com.example.data.model.SkinDef
import com.example.ui.theme.VoidBlack
import com.google.android.filament.IndirectLight
import com.google.android.filament.MaterialInstance
import com.google.android.filament.Skybox
import com.google.android.filament.View
import io.github.sceneview.FrameRatePolicy
import io.github.sceneview.RenderQuality
import io.github.sceneview.SceneView
import io.github.sceneview.loaders.MaterialLoader
import io.github.sceneview.math.Position
import io.github.sceneview.math.Rotation
import io.github.sceneview.math.Scale
import io.github.sceneview.math.Size
import io.github.sceneview.model.ModelInstance
import io.github.sceneview.node.CubeNode as RawCubeNode
import io.github.sceneview.node.ModelNode as RawModelNode
import io.github.sceneview.node.Node as RawNode
import io.github.sceneview.node.SphereNode as RawSphereNode
import io.github.sceneview.node.TorusNode as RawTorusNode
import io.github.sceneview.rememberCameraNode
import io.github.sceneview.rememberEngine
import io.github.sceneview.rememberMainLightNode
import io.github.sceneview.rememberMaterialLoader
import io.github.sceneview.rememberModelLoader
import io.github.sceneview.rememberRenderInvalidator
import io.github.sceneview.rememberView
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

private const val MAX_LOOT_NODES = 32
private const val MAX_VEHICLE_NODES = 6
private const val MAX_GLOO_NODES = 12
private const val MAX_TRACER_NODES = 24
private const val MAX_SPARK_NODES = 36
private const val MAX_ZONE_NODES = 10
private const val MAX_PIN_NODES = 6
private const val MAX_HOLO_SLOTS = 2
private const val COMBAT_FOV_DEG = 62f

private data class CombatInstancePlan(
    val playerSlot: Pair<GlbHeroModel, Int>,
    val botSlots: Map<String, Pair<GlbHeroModel, Int>>,
    val holoSlots: List<Pair<GlbHeroModel, Int>>,
    val counts: Map<GlbHeroModel, Int>
)

private fun buildInstancePlan(engine: CombatEngine, playerSkin: SkinDef?): CombatInstancePlan {
    val counts = linkedMapOf<GlbHeroModel, Int>()
    fun allocate(model: GlbHeroModel): Pair<GlbHeroModel, Int> {
        val idx = counts[model] ?: 0
        counts[model] = idx + 1
        return model to idx
    }

    val effectivePlayerSkin = playerSkin ?: GameCatalog.skin(GameCatalog.DEFAULT_SKIN_ID)
    val playerModel = GlbCharacterResolver.resolve(engine.player.character, effectivePlayerSkin)
    val playerSlot = allocate(playerModel)

    val botSlots = linkedMapOf<String, Pair<GlbHeroModel, Int>>()
    for (bot in engine.bots) {
        val botSkin = GameCatalog.skin(GameCatalog.normalizeSkinId(bot.skinId))
        val botModel = GlbCharacterResolver.resolve(bot.character, botSkin)
        botSlots[bot.id] = allocate(botModel)
    }

    val holoCount = if (engine.player.character.id == CharacterId.LYRA) MAX_HOLO_SLOTS else 0
    val holoSlots = (0 until holoCount).map { allocate(playerModel) }

    return CombatInstancePlan(
        playerSlot = playerSlot,
        botSlots = botSlots,
        holoSlots = holoSlots,
        counts = counts
    )
}

private enum class GlbAnim(val clipName: String, val loop: Boolean, val holdLastFrame: Boolean = false) {
    IDLE("idle", loop = true),
    WALK("walk", loop = true),
    RUN("run", loop = true),
    JUMP("jump", loop = false),
    SHOOT("shoot", loop = true),
    RUN_SHOOT("run_shoot", loop = true),
    RELOAD("reload", loop = true),
    HEAL("heal", loop = true),
    CROUCH("crouch", loop = true),
    SLIDE("slide", loop = false),
    DEATH("death", loop = false, holdLastFrame = true)
}

private const val SLIDE_ANIM_DURATION_SEC = 0.8f

private fun resolveFighterAnim(entity: FighterEntity, wasSliding: Boolean = false): GlbAnim {
    if (!entity.alive) return GlbAnim.DEATH
    if (entity.slideTimer > 0f) return GlbAnim.SLIDE
    if (entity.healAnimTimer > 0f) return GlbAnim.HEAL
    if (entity.reloadingSec > 0f) return GlbAnim.RELOAD
    if (!entity.grounded) return GlbAnim.JUMP
    val speedSq = entity.vel.x * entity.vel.x + entity.vel.z * entity.vel.z
    val isMoving = speedSq > 0.25f || entity.isMovingDummy
    val isShooting = entity.shootAnimTimer > 0f || entity.muzzleFlash > 0f
    if (isShooting) {
        return if (isMoving) GlbAnim.RUN_SHOOT else GlbAnim.SHOOT
    }
    if (entity.crouching || entity.downed) return GlbAnim.CROUCH
    if (isMoving) {
        return if (wasSliding || entity.sprinting || speedSq > 22f) GlbAnim.RUN else GlbAnim.WALK
    }
    return GlbAnim.IDLE
}

private const val ANIM_BLEND_SEC = 0.2f

private class ActorAnimState(
    var current: GlbAnim? = null,
    var clipIndex: Int = -1,
    var timeSec: Float = 0f,
    var previous: GlbAnim? = null,
    var previousIndex: Int = -1,
    var previousTimeSec: Float = 0f,
    var blendSec: Float = 0f,
    var pausedByCulling: Boolean = false
)

/** Time inside a clip: loops wrap around, one-shot clips hold their last frame. */
private fun clipTime(anim: GlbAnim, timeSec: Float, durationSec: Float): Float {
    if (durationSec <= 0f) return 0f
    // Filament wraps time == duration back to the first frame, so stop just before the end.
    return if (anim.loop) timeSec % durationSec
    else timeSec.coerceAtMost((durationSec - 0.001f).coerceAtLeast(0f))
}

private fun clipSpeed(anim: GlbAnim, durationSec: Float): Float =
    if (anim == GlbAnim.SLIDE && durationSec > 0f) {
        (durationSec / SLIDE_ANIM_DURATION_SEC).coerceIn(0.25f, 3f)
    } else {
        1f
    }

private fun updateModelAnimation(
    node: RawModelNode?,
    state: ActorAnimState,
    desired: GlbAnim,
    dt: Float
) {
    if (node == null) return
    try {
        // Poses are driven here, so SceneView's own autoplay must stay off.
        node.playingAnimations.clear()
        val animator = node.animator

        if (state.current != desired) {
            var index = -1
            for (i in 0 until node.animationCount) {
                if (animator.getAnimationName(i) == desired.clipName) {
                    index = i
                    break
                }
            }
            if (index < 0) return

            val old = state.current
            state.previous = old
            state.previousIndex = state.clipIndex
            state.previousTimeSec = state.timeSec
            state.blendSec = 0f
            // Keep the stride phase between walk and run shoot so the feet do not jump.
            val locomotion = setOf(GlbAnim.WALK, GlbAnim.RUN, GlbAnim.RUN_SHOOT)
            state.timeSec = if (old != null && old in locomotion && desired in locomotion) {
                val oldDur = animator.getAnimationDuration(state.previousIndex)
                val newDur = animator.getAnimationDuration(index)
                if (oldDur > 0f) (state.timeSec % oldDur) / oldDur * newDur else 0f
            } else {
                0f
            }
            state.current = desired
            state.clipIndex = index
        } else {
            state.timeSec += dt * clipSpeed(desired, animator.getAnimationDuration(state.clipIndex))
        }

        animator.applyAnimation(
            state.clipIndex,
            clipTime(desired, state.timeSec, animator.getAnimationDuration(state.clipIndex))
        )

        val previous = state.previous
        if (previous != null && state.previousIndex >= 0) {
            state.blendSec += dt
            state.previousTimeSec += dt
            val x = (state.blendSec / ANIM_BLEND_SEC).coerceIn(0f, 1f)
            if (x < 1f) {
                animator.applyCrossFade(
                    state.previousIndex,
                    clipTime(previous, state.previousTimeSec, animator.getAnimationDuration(state.previousIndex)),
                    x * x * (3f - 2f * x)
                )
            } else {
                state.previous = null
            }
        }
        animator.updateBoneMatrices()
    } catch (_: Exception) {
        // Ignore if model node is being torn down during screen exit
    }
}

private class CombatDynamicNodes {
    var playerWrap: RawNode? = null
    var playerModelNode: RawModelNode? = null
    val playerAnim = ActorAnimState()
    var playerWing: RawCubeNode? = null
    val botWraps = HashMap<String, RawNode>()
    val botModelNodes = HashMap<String, RawModelNode>()
    val botAnims = HashMap<String, ActorAnimState>()
    val botDownedRings = HashMap<String, RawTorusNode>()
    val holoWraps = arrayOfNulls<RawNode>(MAX_HOLO_SLOTS)
    val holoModelNodes = arrayOfNulls<RawModelNode>(MAX_HOLO_SLOTS)
    val holoAnims = Array(MAX_HOLO_SLOTS) { ActorAnimState() }

    var dropshipWrap: RawNode? = null
    var safeZoneRing: RawTorusNode? = null
    var patrolAirship: RawNode? = null

    val lootBoxes = arrayOfNulls<RawCubeNode>(MAX_LOOT_NODES)
    val lootRings = arrayOfNulls<RawTorusNode>(MAX_LOOT_NODES)
    val vehicleWraps = arrayOfNulls<RawNode>(MAX_VEHICLE_NODES)
    val glooBodies = arrayOfNulls<RawCubeNode>(MAX_GLOO_NODES)
    val glooTops = arrayOfNulls<RawCubeNode>(MAX_GLOO_NODES)
    val tracerNodes = arrayOfNulls<RawCubeNode>(MAX_TRACER_NODES)
    val sparkNodes = arrayOfNulls<RawSphereNode>(MAX_SPARK_NODES)
    val zoneRings = arrayOfNulls<RawTorusNode>(MAX_ZONE_NODES)
    val pinBeacons = arrayOfNulls<RawCubeNode>(MAX_PIN_NODES)
    val pinRings = arrayOfNulls<RawTorusNode>(MAX_PIN_NODES)
}

private class CombatMaterialBank(private val loader: MaterialLoader) {
    private val lit = HashMap<Long, MaterialInstance>()
    private val unlit = HashMap<Long, MaterialInstance>()

    fun lit(argb: Long, metallic: Float = 0.08f, roughness: Float = 0.55f): MaterialInstance {
        val key = argb xor (metallic * 100f).toLong().shl(33) xor (roughness * 100f).toLong().shl(44)
        return lit.getOrPut(key) {
            loader.createColorInstance(Color(argb), metallic = metallic, roughness = roughness)
        }
    }

    fun unlit(argb: Long): MaterialInstance =
        unlit.getOrPut(argb) { loader.createUnlitColorInstance(Color(argb)) }
}

@Composable
internal fun Cyber3DCombatSceneView(
    engine: CombatEngine,
    quality: GraphicsQuality,
    inputProvider: () -> PlayerInputState,
    onHudSnapshot: (HudSnapshot) -> Unit,
    onFpsSample: (Int) -> Unit,
    modifier: Modifier = Modifier,
    skin: SkinDef? = null,
    shadowsEnabled: Boolean = true
) {
    val context = LocalContext.current
    val inPreview = LocalInspectionMode.current

    val currentInputProvider by rememberUpdatedState(inputProvider)
    val currentOnHud by rememberUpdatedState(onHudSnapshot)
    val currentOnFps by rememberUpdatedState(onFpsSample)

    val effectivePlayerSkin = remember(skin?.id) {
        GameCatalog.skin(GameCatalog.normalizeSkinId(skin?.id))
    }
    val plan = remember(engine, effectivePlayerSkin.id) {
        buildInstancePlan(engine, effectivePlayerSkin)
    }

    var retryToken by remember { mutableIntStateOf(0) }
    var resolvedUris by remember(plan) { mutableStateOf<Map<GlbHeroModel, String>?>(null) }
    var loadError by remember(plan) { mutableStateOf<String?>(null) }

    LaunchedEffect(plan, retryToken, inPreview) {
        if (inPreview) return@LaunchedEffect
        loadError = null
        val models = plan.counts.keys.toList()
        val cached = models.mapNotNull { m ->
            GlbModelCache.getCachedUriIfValid(context, m)?.let { m to it }
        }.toMap()
        if (cached.size == models.size) {
            resolvedUris = cached
            return@LaunchedEffect
        }
        resolvedUris = null
        val results = coroutineScope {
            models.map { m ->
                async { m to GlbModelCache.getOrDownloadModelUri(context, m) }
            }.awaitAll()
        }
        val firstErr = results.firstOrNull { it.second.isFailure }
        if (firstErr != null) {
            val err = firstErr.second.exceptionOrNull()
            loadError = err?.localizedMessage?.takeIf { it.isNotBlank() }
                ?: "Error al descargar ${firstErr.first.fileName}"
        } else {
            resolvedUris = results.associate { (m, r) -> m to r.getOrThrow() }
        }
    }

    Box(modifier = modifier.background(VoidBlack)) {
        if (inPreview) {
            CharacterModelLoadingOverlay(
                progressFraction = null,
                modifier = Modifier.align(Alignment.Center)
            )
            return@Box
        }

        val errorMsg = loadError
        val uris = resolvedUris
        when {
            errorMsg != null -> {
                CharacterModelErrorOverlay(
                    message = errorMsg,
                    onRetry = { retryToken++ },
                    modifier = Modifier.align(Alignment.Center)
                )
            }
            uris == null -> {
                CharacterModelLoadingOverlay(
                    progressFraction = null,
                    modifier = Modifier.align(Alignment.Center)
                )
            }
            else -> {
                CombatInstancedScene(
                    engine = engine,
                    plan = plan,
                    uris = uris,
                    quality = quality,
                    shadowsEnabled = shadowsEnabled,
                    onRetry = { retryToken++ },
                    getInput = { currentInputProvider() },
                    onHud = { currentOnHud(it) },
                    onFps = { currentOnFps(it) },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}

@Composable
private fun CombatInstancedScene(
    engine: CombatEngine,
    plan: CombatInstancePlan,
    uris: Map<GlbHeroModel, String>,
    quality: GraphicsQuality,
    shadowsEnabled: Boolean,
    onRetry: () -> Unit,
    getInput: () -> PlayerInputState,
    onHud: (HudSnapshot) -> Unit,
    onFps: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val svEngine = rememberEngine()
    val svView = rememberView(svEngine)
    val invalidator = rememberRenderInvalidator()
    val modelLoader = rememberModelLoader(svEngine)
    val materialLoader = rememberMaterialLoader(svEngine)
    val materials = remember(materialLoader) { CombatMaterialBank(materialLoader) }

    val isNeoCity = engine.map.id == MapId.NEON_CITY
    val neoCityGeo = remember(isNeoCity, engine.map.halfSize) {
        if (isNeoCity) NeoCitySceneBuilder.build(engine.map.halfSize) else null
    }
    val mainLightNode = rememberMainLightNode(svEngine) {
        intensity = if (isNeoCity) 220_000f else 120_000f
        isShadowCaster = false
    }
    val neoSkybox = remember(svEngine, isNeoCity) {
        if (!isNeoCity) null
        else runCatching { Skybox.Builder().color(0.11f, 0.14f, 0.30f, 1.0f).build(svEngine) }.getOrNull()
    }
    val neoIndirectLight = remember(svEngine, isNeoCity) {
        if (!isNeoCity) null
        else runCatching {
            IndirectLight.Builder()
                .irradiance(1, floatArrayOf(0.88f, 0.94f, 1.12f))
                .intensity(42_000f)
                .build(svEngine)
        }.getOrNull()
    }
    DisposableEffect(svEngine, neoSkybox, neoIndirectLight) {
        onDispose {
            runCatching { neoSkybox?.let { svEngine.destroySkybox(it) } }
            runCatching { neoIndirectLight?.let { svEngine.destroyIndirectLight(it) } }
        }
    }
    val isLowQuality = quality == GraphicsQuality.LOW || quality == GraphicsQuality.MEDIUM

    val cameraNode = rememberCameraNode(svEngine) {
        position = Position(engine.cameraPos.x, engine.cameraPos.y, engine.cameraPos.z)
    }

    var instancesMap by remember(plan, uris) { mutableStateOf<Map<GlbHeroModel, List<ModelInstance>>?>(null) }
    var instancingError by remember(plan, uris) { mutableStateOf<String?>(null) }

    LaunchedEffect(modelLoader, plan, uris) {
        instancingError = null
        instancesMap = null
        val loaded = linkedMapOf<GlbHeroModel, List<ModelInstance>>()
        for ((model, needed) in plan.counts) {
            val uri = uris[model]
            if (uri == null) {
                instancingError = "Falta ruta local para ${model.fileName}"
                return@LaunchedEffect
            }
            val list = modelLoader.loadInstancedModel(uri, needed)
            if (list.size < needed) {
                instancingError = "No se pudo instanciar ${model.fileName} (${list.size}/$needed)"
                return@LaunchedEffect
            }
            loaded[model] = list
        }
        instancesMap = loaded
    }

    val nodes = remember(engine) { CombatDynamicNodes() }
    var viewportW by remember { mutableIntStateOf(1280) }
    var viewportH by remember { mutableIntStateOf(720) }

    val frameState = remember(engine) {
        object {
            var lastNs = 0L
            var totalTime = 0f
            var hudAccum = 0f
            var fpsAccum = 0f
            var fpsFrames = 0
            val viewMat = FloatArray(16)
            val projMat = FloatArray(16)
            val vpMat = FloatArray(16)
            val inVec = FloatArray(4)
            val outVec = FloatArray(4)
        }
    }

    val renderQuality = RenderQuality.Performance

    val readyInstances = instancesMap
    Box(
        modifier = modifier.onSizeChanged { sz ->
            if (sz.width > 0 && sz.height > 0) {
                viewportW = sz.width
                viewportH = sz.height
            }
        }
    ) {
        if (readyInstances != null) {
            SceneView(
                modifier = Modifier.fillMaxSize(),
                engine = svEngine,
                view = svView,
                renderInvalidator = invalidator,
                modelLoader = modelLoader,
                materialLoader = materialLoader,
                cameraNode = cameraNode,
                mainLightNode = mainLightNode,
                cameraManipulator = null,
                autoCenterContent = false,
                isOpaque = true,
                renderQuality = renderQuality,
                frameRatePolicy = FrameRatePolicy.Continuous(),
                onAnimationFrame = { nowNs ->
                    val dt = if (frameState.lastNs == 0L) {
                        1f / 60f
                    } else {
                        ((nowNs - frameState.lastNs) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
                    }
                    frameState.lastNs = nowNs
                    frameState.totalTime += dt

                    engine.step(dt, getInput())

                    val cam = engine.cameraPos
                    val tgt = engine.cameraTarget
                    cameraNode.position = Position(cam.x, cam.y, cam.z)
                    cameraNode.lookAt(Position(tgt.x, tgt.y, tgt.z))

                    syncDynamicCombatNodes(engine, nodes, frameState.totalTime, dt, isLowQuality)

                    frameState.fpsAccum += dt
                    frameState.fpsFrames++
                    if (frameState.fpsAccum >= 0.5f) {
                        val fps = (frameState.fpsFrames / frameState.fpsAccum).toInt().coerceIn(1, 120)
                        onFps(fps)
                        frameState.fpsAccum = 0f
                        frameState.fpsFrames = 0
                    }

                    frameState.hudAccum += dt
                    if (frameState.hudAccum >= 0.033f) {
                        frameState.hudAccum = 0f
                        val aspect = (viewportW.toFloat() / viewportH.coerceAtLeast(1).toFloat()).coerceIn(0.5f, 3f)
                        Matrix.perspectiveM(frameState.projMat, 0, COMBAT_FOV_DEG, aspect, 0.25f, 220f)
                        Matrix.setLookAtM(frameState.viewMat, 0, cam.x, cam.y, cam.z, tgt.x, tgt.y, tgt.z, 0f, 1f, 0f)
                        Matrix.multiplyMM(frameState.vpMat, 0, frameState.projMat, 0, frameState.viewMat, 0)

                        val projected = engine.activeDamagePopups.mapNotNull { pop ->
                            val v = frameState.inVec
                            val o = frameState.outVec
                            v[0] = pop.worldPos.x
                            v[1] = pop.worldPos.y
                            v[2] = pop.worldPos.z
                            v[3] = 1f
                            Matrix.multiplyMV(o, 0, frameState.vpMat, 0, v, 0)
                            if (o[3] <= 0.1f) return@mapNotNull null
                            val ndcX = o[0] / o[3]
                            val ndcY = o[1] / o[3]
                            if (ndcX < -1.1f || ndcX > 1.1f || ndcY < -1.1f || ndcY > 1.1f) return@mapNotNull null
                            ProjectedDamagePopup(
                                id = pop.id,
                                normX = (ndcX * 0.5f + 0.5f).coerceIn(0.02f, 0.98f),
                                normY = (-ndcY * 0.5f + 0.5f).coerceIn(0.05f, 0.95f),
                                amount = pop.amount,
                                isCrit = pop.isCrit,
                                alpha = (pop.life / pop.maxLife).coerceIn(0f, 1f)
                            )
                        }
                        onHud(engine.snapshot(projected))
                    }
                }
            ) {
                val map = engine.map
                val hs = map.halfSize
                val showTrim = !isLowQuality

                if (neoCityGeo != null) {
                    // Cyberpunk Neo City: streets, sidewalks, painted lines, lit buildings, neon signs,
                    // cars, crates, barrels, walls, skybridges, skyline & night sky (reusing cached materials)
                    for (b in neoCityGeo.boxes) {
                        if (b.detailOnly && !showTrim) continue
                        CubeNode(
                            size = Size(b.sx, b.sy, b.sz),
                            position = Position(b.x, b.y, b.z),
                            materialInstance = if (b.unlit) {
                                materials.unlit(b.color)
                            } else {
                                materials.lit(b.color, metallic = b.metallic, roughness = b.roughness)
                            }
                        )
                    }
                    for (c in neoCityGeo.cylinders) {
                        CylinderNode(
                            radius = c.radius,
                            height = c.height,
                            position = Position(c.x, c.y, c.z),
                            rotation = if (c.rotZDeg != 0f) Rotation(z = c.rotZDeg) else Rotation(),
                            materialInstance = if (c.unlit) {
                                materials.unlit(c.color)
                            } else {
                                materials.lit(c.color, metallic = c.metallic, roughness = c.roughness)
                            }
                        )
                    }
                    for (s in neoCityGeo.spheres) {
                        SphereNode(
                            radius = s.radius,
                            position = Position(s.x, s.y, s.z),
                            materialInstance = materials.unlit(s.color)
                        )
                    }
                } else {
                    // Arena floor
                    CubeNode(
                        size = Size(hs * 2f + 12f, 0.5f, hs * 2f + 12f),
                        position = Position(0f, -0.25f, 0f),
                        materialInstance = materials.lit(map.floorColor, metallic = 0.08f, roughness = 0.72f)
                    )

                    // Map blocks & neon trim
                    for (block in map.blocks) {
                        CubeNode(
                            size = Size(block.hx * 2f, block.hy * 2f, block.hz * 2f),
                            position = Position(block.cx, block.cy, block.cz),
                            materialInstance = materials.lit(block.color, metallic = 0.16f, roughness = 0.52f)
                        )
                        if (showTrim && block.hasNeonTrim) {
                            CubeNode(
                                size = Size(block.hx * 2f + 0.06f, 0.12f, block.hz * 2f + 0.06f),
                                position = Position(block.cx, block.maxY - 0.14f, block.cz),
                                materialInstance = materials.unlit(block.trimColor)
                            )
                        }
                    }
                }

                // Ambient patrol airship
                Node(apply = { nodes.patrolAirship = this }) {
                    CubeNode(size = Size(3.6f, 1.3f, 7.6f), materialInstance = materials.lit(0xFF1E293B, 0.2f, 0.5f))
                    CubeNode(size = Size(9.4f, 0.22f, 1.8f), position = Position(0f, -0.2f, 0f), materialInstance = materials.lit(0xFF0F172A, 0.25f, 0.55f))
                    CubeNode(size = Size(2.0f, 0.4f, 2.2f), position = Position(0f, 0.5f, -1.8f), materialInstance = materials.unlit(0xFF00E5FF))
                }

                // BR Dropship
                Node(apply = { nodes.dropshipWrap = this; isVisible = false }) {
                    CubeNode(size = Size(3.2f, 1.4f, 8.6f), materialInstance = materials.lit(0xFF1E293B, 0.25f, 0.45f))
                    CubeNode(size = Size(11.5f, 0.25f, 2.2f), position = Position(0f, -0.2f, 0f), materialInstance = materials.lit(0xFF0F172A, 0.25f, 0.5f))
                    CubeNode(size = Size(2.4f, 0.55f, 2.2f), position = Position(0f, 0.6f, -2.2f), materialInstance = materials.unlit(0xFF00E5FF))
                    SphereNode(radius = 0.7f, position = Position(-1.3f, -0.2f, 4.4f), materialInstance = materials.unlit(0xFF9D4EDD))
                    SphereNode(radius = 0.7f, position = Position(1.3f, -0.2f, 4.4f), materialInstance = materials.unlit(0xFF00E5FF))
                }

                // BR Safe zone ring
                TorusNode(
                    majorRadius = 1.0f,
                    minorRadius = 0.03f,
                    majorSegments = 48,
                    minorSegments = 8,
                    materialInstance = materials.unlit(0xFF00E5FF),
                    apply = { nodes.safeZoneRing = this; isVisible = engine.mode.isBattleRoyale }
                )

                // Player GLB instance (animations driven by fighter state)
                val playerInstance = readyInstances[plan.playerSlot.first]?.get(plan.playerSlot.second)
                if (playerInstance != null) {
                    val glider = GameCatalog.glider(engine.selectedGliderId)
                    Node(apply = { nodes.playerWrap = this }) {
                        ModelNode(
                            modelInstance = playerInstance,
                            autoAnimate = false,
                            scaleToUnits = 1.85f,
                            centerOrigin = Position(x = 0f, y = -1f, z = 0f),
                            apply = { nodes.playerModelNode = this }
                        )
                        CubeNode(
                            size = Size(3.8f, 0.16f, 1.75f),
                            position = Position(0f, 2.65f, 0f),
                            materialInstance = materials.lit(glider.primaryColor, 0.25f, 0.45f),
                            apply = { nodes.playerWing = this; isVisible = false }
                        )
                    }
                }

                // Bots / Allies GLB instances (reusing loaded models)
                for (bot in engine.bots) {
                    val slot = plan.botSlots[bot.id] ?: continue
                    val botInst = readyInstances[slot.first]?.get(slot.second) ?: continue
                    Node(apply = { nodes.botWraps[bot.id] = this }) {
                        ModelNode(
                            modelInstance = botInst,
                            autoAnimate = false,
                            scaleToUnits = 1.85f,
                            centerOrigin = Position(x = 0f, y = -1f, z = 0f),
                            apply = { nodes.botModelNodes[bot.id] = this }
                        )
                        TorusNode(
                            majorRadius = 0.85f,
                            minorRadius = 0.05f,
                            majorSegments = 20,
                            minorSegments = 6,
                            position = Position(0f, 0.08f, 0f),
                            materialInstance = materials.unlit(0xFFFFC83D),
                            apply = { nodes.botDownedRings[bot.id] = this; isVisible = false }
                        )
                    }
                }

                // Hologram decoys reusing player's GLB model (only allocated when player is Lyra)
                for (i in plan.holoSlots.indices) {
                    val slot = plan.holoSlots[i]
                    val holoInst = readyInstances[slot.first]?.get(slot.second) ?: continue
                    Node(apply = { nodes.holoWraps[i] = this; isVisible = false }) {
                        ModelNode(
                            modelInstance = holoInst,
                            autoAnimate = false,
                            scaleToUnits = 1.85f,
                            centerOrigin = Position(x = 0f, y = -1f, z = 0f),
                            apply = { nodes.holoModelNodes[i] = this }
                        )
                    }
                }

                // Pooled Loot Nodes
                for (i in 0 until MAX_LOOT_NODES) {
                    CubeNode(
                        size = Size(0.5f, 0.45f, 0.5f),
                        materialInstance = materials.unlit(0xFFFFC83D),
                        apply = { nodes.lootBoxes[i] = this; isVisible = false }
                    )
                    TorusNode(
                        majorRadius = 0.65f,
                        minorRadius = 0.03f,
                        majorSegments = 16,
                        minorSegments = 6,
                        materialInstance = materials.unlit(0xFF00E5FF),
                        apply = { nodes.lootRings[i] = this; isVisible = false }
                    )
                }

                // Pooled Vehicle Nodes
                for (i in 0 until MAX_VEHICLE_NODES) {
                    Node(apply = { nodes.vehicleWraps[i] = this; isVisible = false }) {
                        CubeNode(size = Size(1.85f, 0.72f, 3.3f), position = Position(0f, 0.55f, 0f), materialInstance = materials.lit(0xFF141E38, 0.35f, 0.4f))
                        CubeNode(size = Size(1.5f, 0.48f, 1.6f), position = Position(0f, 1.05f, 0.15f), materialInstance = materials.unlit(0xFF00E5FF))
                        CubeNode(size = Size(1.55f, 0.14f, 0.12f), position = Position(0f, 0.55f, -1.68f), materialInstance = materials.unlit(0xFFFF2A85))
                    }
                }

                // Pooled Gloo Walls
                for (i in 0 until MAX_GLOO_NODES) {
                    CubeNode(
                        size = Size(1f, 1f, 1f),
                        materialInstance = materials.lit(0xFF00E5FF, 0.25f, 0.3f),
                        apply = { nodes.glooBodies[i] = this; isVisible = false }
                    )
                    CubeNode(
                        size = Size(1f, 1f, 1f),
                        materialInstance = materials.unlit(0xFF80F5FF),
                        apply = { nodes.glooTops[i] = this; isVisible = false }
                    )
                }

                // Pooled Tracers & Sparks
                for (i in 0 until MAX_TRACER_NODES) {
                    CubeNode(
                        size = Size(0.06f, 0.06f, 1f),
                        materialInstance = materials.unlit(0xFF00F6FF),
                        apply = { nodes.tracerNodes[i] = this; isVisible = false }
                    )
                }
                for (i in 0 until MAX_SPARK_NODES) {
                    SphereNode(
                        radius = 0.09f,
                        stacks = 6,
                        slices = 8,
                        materialInstance = materials.unlit(0xFFFFD54F),
                        apply = { nodes.sparkNodes[i] = this; isVisible = false }
                    )
                }

                // Pooled Ability Zones & Map Pins
                for (i in 0 until MAX_ZONE_NODES) {
                    TorusNode(
                        majorRadius = 1.0f,
                        minorRadius = 0.06f,
                        majorSegments = 24,
                        minorSegments = 6,
                        materialInstance = materials.unlit(0xFF00E5FF),
                        apply = { nodes.zoneRings[i] = this; isVisible = false }
                    )
                }
                for (i in 0 until MAX_PIN_NODES) {
                    CubeNode(
                        size = Size(0.14f, 11f, 0.14f),
                        materialInstance = materials.unlit(0xFFFFC83D),
                        apply = { nodes.pinBeacons[i] = this; isVisible = false }
                    )
                    TorusNode(
                        majorRadius = 1.3f,
                        minorRadius = 0.07f,
                        majorSegments = 18,
                        minorSegments = 6,
                        materialInstance = materials.unlit(0xFFFFC83D),
                        apply = { nodes.pinRings[i] = this; isVisible = false }
                    )
                }
            }
        }

        val err = instancingError
        when {
            err != null -> CharacterModelErrorOverlay(
                message = err,
                onRetry = onRetry,
                modifier = Modifier.align(Alignment.Center)
            )
            readyInstances == null -> CharacterModelLoadingOverlay(
                progressFraction = null,
                modifier = Modifier.align(Alignment.Center)
            )
        }
    }

    // Apply after SceneView so renderQuality preset cannot re-enable shadows, post-processing, or full resolution
    LaunchedEffect(svView, mainLightNode, isLowQuality, readyInstances, neoSkybox, neoIndirectLight) {
        mainLightNode?.isShadowCaster = false
        if (isNeoCity) {
            mainLightNode?.intensity = 220_000f
        }
        try {
            if (isNeoCity) {
                svView.scene?.let { sc ->
                    if (neoSkybox != null) sc.skybox = neoSkybox
                    if (neoIndirectLight != null) sc.indirectLight = neoIndirectLight
                }
            }
            svView.isShadowingEnabled = false
            svView.isPostProcessingEnabled = false
            svView.antiAliasing = View.AntiAliasing.NONE
            svView.multiSampleAntiAliasingOptions = svView.multiSampleAntiAliasingOptions.apply {
                enabled = false
            }
            svView.ambientOcclusionOptions = svView.ambientOcclusionOptions.apply {
                enabled = false
            }
            svView.bloomOptions = svView.bloomOptions.apply {
                enabled = false
            }
            svView.depthOfFieldOptions = svView.depthOfFieldOptions.apply {
                enabled = false
            }
            svView.vignetteOptions = svView.vignetteOptions.apply {
                enabled = false
            }
            svView.dynamicResolutionOptions = svView.dynamicResolutionOptions.apply {
                enabled = true
                homogeneousScaling = true
                this.quality = View.QualityLevel.LOW
                minScale = if (isLowQuality) 0.45f else 0.70f
                maxScale = if (isLowQuality) 0.60f else 0.85f
            }
            invalidator.requestRender()
        } catch (_: Exception) {
            // Ignore if Filament view is tearing down
        }
    }
}

private fun isAnimCulled(
    camX: Float, camY: Float, camZ: Float,
    fwdX: Float, fwdY: Float, fwdZ: Float,
    targetPos: Vec3,
    maxDistSq: Float
): Boolean {
    val dx = targetPos.x - camX
    val dy = (targetPos.y + 0.9f) - camY
    val dz = targetPos.z - camZ
    val distSq = dx * dx + dy * dy + dz * dz
    if (distSq > maxDistSq) return true
    if (distSq <= 16f) return false
    val invLen = 1f / sqrt(distSq)
    val dot = (dx * fwdX + dy * fwdY + dz * fwdZ) * invLen
    return dot < 0.05f
}

private fun syncDynamicCombatNodes(
    engine: CombatEngine,
    nodes: CombatDynamicNodes,
    totalTime: Float,
    dt: Float,
    isLowQuality: Boolean
) {
    val radToDeg = 180f / PI.toFloat()
    val cam = engine.cameraPos
    val tgt = engine.cameraTarget
    val fdx = tgt.x - cam.x
    val fdy = tgt.y - cam.y
    val fdz = tgt.z - cam.z
    val fInv = 1f / sqrt((fdx * fdx + fdy * fdy + fdz * fdz).coerceAtLeast(0.0001f))
    val fwdX = fdx * fInv
    val fwdY = fdy * fInv
    val fwdZ = fdz * fInv
    val maxAnimDistSq = if (isLowQuality) 24f * 24f else 42f * 42f

    // Player (stays visible when dead so death animation finishes and holds its last pose)
    val p = engine.player
    val pVisible = engine.brPhase != BrPhase.DROPSHIP
    nodes.playerWrap?.let { wrap ->
        wrap.isVisible = pVisible
        if (pVisible) {
            wrap.position = Position(p.pos.x, p.pos.y, p.pos.z)
            wrap.rotation = Rotation(y = p.yaw * radToDeg)
            wrap.scale = Scale(1f)
            updateModelAnimation(nodes.playerModelNode, nodes.playerAnim, resolveFighterAnim(p, nodes.playerAnim.current == GlbAnim.SLIDE), dt)
        }
    }
    nodes.playerWing?.isVisible = p.alive && engine.brPhase == BrPhase.PARACHUTE

    // Bots (skip animating distant or off-camera alive bots; dead bots finish death pose once and freeze)
    for (b in engine.bots) {
        val wrap = nodes.botWraps[b.id] ?: continue
        wrap.isVisible = true
        wrap.position = Position(b.pos.x, b.pos.y, b.pos.z)
        wrap.rotation = Rotation(y = b.yaw * radToDeg)
        wrap.scale = Scale(1f)
        val animState = nodes.botAnims.getOrPut(b.id) { ActorAnimState() }
        val botNode = nodes.botModelNodes[b.id]
        val culled = b.alive && isAnimCulled(cam.x, cam.y, cam.z, fwdX, fwdY, fwdZ, b.pos, maxAnimDistSq)
        if (culled) {
            if (!animState.pausedByCulling) {
                animState.pausedByCulling = true
                try {
                    botNode?.playingAnimations?.clear()
                } catch (_: Exception) {
                }
            }
        } else {
            if (animState.pausedByCulling) {
                animState.pausedByCulling = false
                animState.current = null
            }
            updateModelAnimation(botNode, animState, resolveFighterAnim(b, animState.current == GlbAnim.SLIDE), dt)
        }
        nodes.botDownedRings[b.id]?.let { ring ->
            ring.isVisible = b.alive && b.downed
            if (b.alive && b.downed) {
                ring.rotation = Rotation(y = totalTime * 120f)
            }
        }
    }

    // Holograms
    val holos = engine.holograms
    for (i in 0 until MAX_HOLO_SLOTS) {
        val wrap = nodes.holoWraps[i] ?: continue
        if (i < holos.size) {
            val h = holos[i]
            wrap.isVisible = true
            wrap.position = Position(h.pos.x, h.pos.y, h.pos.z)
            wrap.rotation = Rotation(y = h.yaw * radToDeg)
            val holoState = nodes.holoAnims[i]
            val holoNode = nodes.holoModelNodes[i]
            val culled = isAnimCulled(cam.x, cam.y, cam.z, fwdX, fwdY, fwdZ, h.pos, maxAnimDistSq)
            if (culled) {
                if (!holoState.pausedByCulling) {
                    holoState.pausedByCulling = true
                    try {
                        holoNode?.playingAnimations?.clear()
                    } catch (_: Exception) {
                    }
                }
            } else {
                if (holoState.pausedByCulling) {
                    holoState.pausedByCulling = false
                    holoState.current = null
                }
                updateModelAnimation(holoNode, holoState, GlbAnim.IDLE, dt)
            }
        } else {
            wrap.isVisible = false
        }
    }

    // Ambient patrol airship
    val patrolYaw = totalTime * 0.10f
    nodes.patrolAirship?.let { ship ->
        ship.position = Position(cos(patrolYaw) * 28f, 24f, sin(patrolYaw) * 28f)
        ship.rotation = Rotation(y = -patrolYaw * radToDeg)
    }

    // Dropship
    nodes.dropshipWrap?.let { ds ->
        val show = engine.brPhase == BrPhase.DROPSHIP
        ds.isVisible = show
        if (show) {
            val sp = engine.dropshipPos
            ds.position = Position(sp.x, sp.y, sp.z)
        }
    }

    // Safe zone ring
    nodes.safeZoneRing?.let { ring ->
        ring.isVisible = engine.mode.isBattleRoyale
        if (engine.mode.isBattleRoyale) {
            val zr = engine.safeZoneRadius.coerceAtLeast(2f)
            val zc = engine.safeZoneCenter
            ring.position = Position(zc.x, 0.22f, zc.z)
            ring.scale = Scale(zr, 1f, zr)
        }
    }

    // Loot
    var lootIdx = 0
    for (loot in engine.lootItems) {
        if (loot.picked || lootIdx >= MAX_LOOT_NODES) continue
        val bob = sin(totalTime * 3.2f + loot.id) * 0.08f
        nodes.lootBoxes[lootIdx]?.let { box ->
            box.isVisible = true
            box.position = Position(loot.pos.x, if (loot.isChest) 0.45f else 0.36f + bob, loot.pos.z)
            box.rotation = Rotation(y = (totalTime * (if (loot.isChest) 24f else 95f)))
            box.scale = if (loot.isChest) Scale(2.4f, 1.8f, 1.7f) else Scale(1f)
        }
        nodes.lootRings[lootIdx]?.let { ring ->
            ring.isVisible = !loot.isChest
            if (!loot.isChest) {
                ring.position = Position(loot.pos.x, 0.06f, loot.pos.z)
            }
        }
        lootIdx++
    }
    for (i in lootIdx until MAX_LOOT_NODES) {
        nodes.lootBoxes[i]?.isVisible = false
        nodes.lootRings[i]?.isVisible = false
    }

    // Vehicles
    val vehicles = engine.vehicles
    for (i in 0 until MAX_VEHICLE_NODES) {
        val wrap = nodes.vehicleWraps[i] ?: continue
        if (i < vehicles.size) {
            val v = vehicles[i]
            wrap.isVisible = true
            wrap.position = Position(v.pos.x, v.pos.y, v.pos.z)
            wrap.rotation = Rotation(y = v.yaw * radToDeg)
        } else {
            wrap.isVisible = false
        }
    }

    // Gloo walls
    val gloos = engine.glooWalls
    for (i in 0 until MAX_GLOO_NODES) {
        val body = nodes.glooBodies[i] ?: continue
        val top = nodes.glooTops[i] ?: continue
        if (i < gloos.size) {
            val w = gloos[i]
            val h = w.height * w.spawnProgress.coerceIn(0.05f, 1f)
            val yRot = w.yaw * radToDeg
            body.isVisible = true
            body.position = Position(w.cx, h * 0.5f, w.cz)
            body.rotation = Rotation(y = yRot)
            body.scale = Scale(w.width, h, w.thickness * 0.6f)
            top.isVisible = true
            top.position = Position(w.cx, h - 0.08f, w.cz)
            top.rotation = Rotation(y = yRot)
            top.scale = Scale(w.width + 0.08f, 0.14f, w.thickness)
        } else {
            body.isVisible = false
            top.isVisible = false
        }
    }

    // Tracers
    val tracers = engine.tracers
    for (i in 0 until MAX_TRACER_NODES) {
        val node = nodes.tracerNodes[i] ?: continue
        if (i < tracers.size) {
            val t = tracers[i]
            val mid = (t.start + t.end) * 0.5f
            val delta = t.end - t.start
            val len = delta.length().coerceAtLeast(0.1f)
            val yaw = atan2(delta.x, delta.z) * radToDeg
            node.isVisible = true
            node.position = Position(mid.x, mid.y, mid.z)
            node.rotation = Rotation(y = yaw)
            node.scale = Scale(1f, 1f, len)
        } else {
            node.isVisible = false
        }
    }

    // Sparks
    val sparks = engine.particles
    for (i in 0 until MAX_SPARK_NODES) {
        val node = nodes.sparkNodes[i] ?: continue
        if (i < sparks.size) {
            val sp = sparks[i]
            val s = (sp.life / sp.maxLife).coerceIn(0.2f, 1f) * (sp.size * 5f).coerceIn(0.6f, 2.2f)
            node.isVisible = true
            node.position = Position(sp.pos.x, sp.pos.y, sp.pos.z)
            node.scale = Scale(s)
        } else {
            node.isVisible = false
        }
    }

    // Active zones
    val zones = engine.activeZones
    for (i in 0 until MAX_ZONE_NODES) {
        val node = nodes.zoneRings[i] ?: continue
        if (i < zones.size) {
            val z = zones[i]
            node.isVisible = true
            node.position = Position(z.center.x, 0.08f, z.center.z)
            node.scale = Scale(z.radius.coerceAtLeast(0.5f), 1f, z.radius.coerceAtLeast(0.5f))
        } else {
            node.isVisible = false
        }
    }

    // Map pins
    val pins = engine.mapPins
    for (i in 0 until MAX_PIN_NODES) {
        val beacon = nodes.pinBeacons[i] ?: continue
        val ring = nodes.pinRings[i] ?: continue
        if (i < pins.size) {
            val pin = pins[i]
            beacon.isVisible = true
            beacon.position = Position(pin.x, 5.5f, pin.z)
            ring.isVisible = true
            ring.position = Position(pin.x, 0.12f, pin.z)
        } else {
            beacon.isVisible = false
            ring.isVisible = false
        }
    }
}
