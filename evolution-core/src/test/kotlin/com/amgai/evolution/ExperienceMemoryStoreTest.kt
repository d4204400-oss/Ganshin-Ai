package com.amgai.evolution

import com.amgai.aicore.ActionType
import com.amgai.aicore.LearningEventType
import com.amgai.aicore.NetworkObservation
import com.amgai.aicore.Transition
import com.amgai.gamecore.LearnedSkillProgram
import com.amgai.gamecore.LearnedSkillStep
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExperienceMemoryStoreTest {

    @Test
    fun `shared skill identifiers preserve delimiters and unicode`() {
        val root = Files.createTempDirectory("amgai-shared-skill-identifiers").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            val skill = SharedSkillDescriptor(
                skillId = "skill/one;\tمرحلة\n雪",
                nameAr = "مهارة مشتركة",
                sourceGameId = "game/one;\t世界",
                successScore = 0.75,
                updatedAtMs = 1_735_000_000_000L
            )

            store.saveSharedSkill(skill)
            val restored = ExperienceMemoryStore(root).loadSharedSkills()
            assertEquals(listOf(skill), restored)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `shared skill loader accepts legacy rows and rejects unknown format markers`() {
        val root = Files.createTempDirectory("amgai-shared-skill-format").toFile()
        try {
            val shared = root.resolve("shared")
            shared.mkdirs()
            val file = shared.resolve("skills.tsv")
            file.writeText(
                "legacy_skill\tمهارة قديمة\tlegacy_game\t0.5\t100\n" +
                    "unknown_skill\tمهارة مجهولة\tunknown_game\t0.6\t101\tshared-skill-ids-base64url-v99\n"
            )

            val restored = ExperienceMemoryStore(root).loadSharedSkills()

            assertEquals(
                listOf(SharedSkillDescriptor("legacy_skill", "مهارة قديمة", "legacy_game", 0.5, 100L)),
                restored
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `saving shared skills preserves unknown rows for forward compatibility`() {
        val root = Files.createTempDirectory("amgai-shared-skill-preserve").toFile()
        try {
            val shared = root.resolve("shared")
            shared.mkdirs()
            val file = shared.resolve("skills.tsv")
            val unknownRow = "future_skill\tfuture\tfuture_game\t0.7\t102\tshared-skill-ids-base64url-v99"
            file.writeText(unknownRow + "\n")

            ExperienceMemoryStore(root).saveSharedSkill(
                SharedSkillDescriptor("new_skill", "مهارة جديدة", "new_game", 0.8, 103L)
            )

            assertEquals(true, file.readLines().contains(unknownRow))
            assertEquals(
                listOf(SharedSkillDescriptor("new_skill", "مهارة جديدة", "new_game", 0.8, 103L)),
                ExperienceMemoryStore(root).loadSharedSkills()
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `control binding loader ignores rows with unsupported extra columns`() {
        val root = Files.createTempDirectory("amgai-control-binding-schema").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            val binding = com.amgai.gamecore.ControlBinding(
                action = ActionType.JUMP,
                normX = 0.5f,
                normY = 0.6f,
                holdMs = 120L,
                observedEffectScore = 0.25f,
                trials = 3
            )
            store.saveControlBindings("genshin_impact", mapOf(ActionType.JUMP to binding))
            val file = root.resolve("games/genshin_impact/controls.tsv")
            file.appendText("JUMP\t0.4\t0.5\t0.0\t0.0\t120\t0.2\t4\tunknown-column\n")

            val restored = ExperienceMemoryStore(root).loadControlBindings("genshin_impact")

            assertEquals(mapOf(ActionType.JUMP to binding), restored)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `pending policy journal round trips a complete batch and checkpoint marker`() {
        val root = Files.createTempDirectory("amgai-pending-policy-batch").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            val gameId = "genshin_impact"
            val transitions = (0 until 16).map { index ->
                Transition(
                    obs = NetworkObservation(
                        visualGrid = floatArrayOf(index.toFloat(), 0.25f),
                        telemetry = floatArrayOf(0.5f, index / 16f)
                    ),
                    actionIndex = index % ActionType.COUNT,
                    logProb = -0.25f,
                    continuousAction = floatArrayOf(0.1f, -0.2f),
                    value = 0.3f,
                    extrinsicReward = index / 100f,
                    intrinsicReward = 0.02f,
                    done = index == 15,
                    nextObs = NetworkObservation(
                        visualGrid = floatArrayOf(index + 1f, 0.5f),
                        telemetry = floatArrayOf(0.6f, 0.7f)
                    ),
                    hiddenIn = floatArrayOf(0.01f, 0.02f),
                    behaviorProbs = FloatArray(ActionType.COUNT) { 1f / ActionType.COUNT },
                    policyTemperature = 0.9f,
                    continuousControlActive = index % 2 == 0
                )
            }

            store.savePendingTransitions(gameId, 42L, transitions)
            val restored = ExperienceMemoryStore(root).loadPendingTransitions(gameId)

            assertEquals(42L, restored?.baseTrainSteps)
            assertEquals(16, restored?.transitions?.size)
            transitions.zip(restored!!.transitions).forEach { (expected, actual) ->
                assertEquals(expected.actionIndex, actual.actionIndex)
                assertEquals(expected.logProb, actual.logProb, 0f)
                assertEquals(true, expected.continuousAction.contentEquals(actual.continuousAction))
                assertEquals(expected.value, actual.value, 0f)
                assertEquals(expected.extrinsicReward, actual.extrinsicReward, 0f)
                assertEquals(expected.intrinsicReward, actual.intrinsicReward, 0f)
                assertEquals(true, expected.obs.visualGrid.contentEquals(actual.obs.visualGrid))
                assertEquals(true, expected.obs.telemetry.contentEquals(actual.obs.telemetry))
                assertEquals(true, expected.nextObs.visualGrid.contentEquals(actual.nextObs.visualGrid))
                assertEquals(true, expected.nextObs.telemetry.contentEquals(actual.nextObs.telemetry))
                assertEquals(true, expected.hiddenIn.contentEquals(actual.hiddenIn))
                assertEquals(true, expected.behaviorProbs.contentEquals(actual.behaviorProbs))
                assertEquals(expected.policyTemperature, actual.policyTemperature, 0f)
                assertEquals(expected.done, actual.done)
                assertEquals(expected.continuousControlActive, actual.continuousControlActive)
            }

            store.savePendingTransitions(gameId, 43L, emptyList())
            assertEquals(null, ExperienceMemoryStore(root).loadPendingTransitions(gameId))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `malformed pending policy journal is rejected`() {
        val root = Files.createTempDirectory("amgai-corrupt-pending-policy").toFile()
        try {
            val journal = root.resolve("games/genshin_impact/pending_policy_batch.bin")
            journal.parentFile.mkdirs()
            java.io.DataOutputStream(journal.outputStream()).use { out ->
                out.writeInt(0x414D4754)
                out.writeInt(2)
                out.writeLong(7L)
                out.writeInt(0) // Empty batches are represented by an empty file, not a row count.
            }

            val loaded = runCatching {
                ExperienceMemoryStore(root).loadPendingTransitions("genshin_impact")
            }
            assertEquals(true, loaded.isFailure)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `shared fragment contributor identities survive durable snapshots`() {
        val root = Files.createTempDirectory("amgai-skill-memory").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            val original = LearnedSkillProgram(
                skillId = "fragment_shared_route",
                gameId = "genshin_impact",
                triggerSignature = 20L,
                steps = listOf(LearnedSkillStep(
                    action = ActionType.JUMP,
                    expectedStateSignature = 20L,
                    nextStateSignature = 30L,
                    measuredOutcomeSum = 1.5,
                    measuredOutcomeSamples = 2L,
                    delayedOutcomeSum = 0.8525,
                    delayedOutcomeSamples = 2L
                )),
                accumulatedOutcome = 0.0,
                inheritedPriorOutcome = 1.25,
                evidenceCount = 0L,
                derivedFromComposition = true,
                derivedFromSkillId = "parent_route_one",
                contributingSkillIds = linkedSetOf("parent_route_one", "parent_route_two")
            )

            store.saveLearnedSkillPrograms(listOf(original))
            val restored = store.loadLearnedSkillPrograms().single()

            assertEquals(original.skillId, restored.skillId)
            assertEquals(original.contributingSkillIds, restored.contributingSkillIds)
            assertEquals(2L, restored.steps.single().measuredOutcomeSamples)
            assertEquals(1.5, restored.steps.single().measuredOutcomeSum, 1e-9)
            assertEquals(0.8525, restored.steps.single().delayedOutcomeSum, 1e-9)
            assertEquals(2L, restored.steps.single().delayedOutcomeSamples)
        } finally {
            root.deleteRecursively()
        }
    }
    @Test
    fun `contributor identifiers with delimiters and unicode survive persistence`() {
        val root = Files.createTempDirectory("amgai-delimited-contributors").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            val contributors = linkedSetOf(
                "route;with;semicolons",
                "route.with.periods",
                "route\twith\ttabs",
                "مسار-تعلم-雪"
            )
            val original = LearnedSkillProgram(
                skillId = "fragment_delimited_contributors",
                gameId = "genshin_impact",
                triggerSignature = 300L,
                steps = listOf(LearnedSkillStep(
                    action = ActionType.JUMP,
                    expectedStateSignature = 300L,
                    nextStateSignature = 301L
                )),
                accumulatedOutcome = 0.0,
                derivedFromComposition = true,
                contributingSkillIds = contributors
            )

            store.saveLearnedSkillPrograms(listOf(original))
            val restored = ExperienceMemoryStore(root).loadLearnedSkillPrograms().single()

            assertEquals(contributors, restored.contributingSkillIds)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `learned skill and source identifiers preserve delimiters and unicode`() {
        val root = Files.createTempDirectory("amgai-skill-identifiers").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            val original = LearnedSkillProgram(
                skillId = "skill/one\tمرحلة",
                gameId = "game/one;雪",
                triggerSignature = 301L,
                steps = listOf(LearnedSkillStep(
                    action = ActionType.JUMP,
                    expectedStateSignature = 301L,
                    nextStateSignature = 302L
                )),
                accumulatedOutcome = 0.0,
                sourceSkillId = "source;skill\t雪",
                sourceGameId = "source/game\n世界",
                derivedFromComposition = true,
                derivedFromSkillId = "parent/one;雪",
                secondaryDerivedFromSkillId = "parent\ttwo/雪",
                contributingSkillIds = setOf("parent/one;雪")
            )

            store.saveLearnedSkillPrograms(listOf(original))
            val restored = ExperienceMemoryStore(root).loadLearnedSkillPrograms().single()

            assertEquals(original.skillId, restored.skillId)
            assertEquals(original.gameId, restored.gameId)
            assertEquals(original.sourceSkillId, restored.sourceSkillId)
            assertEquals(original.sourceGameId, restored.sourceGameId)
            assertEquals(original.derivedFromSkillId, restored.derivedFromSkillId)
            assertEquals(original.secondaryDerivedFromSkillId, restored.secondaryDerivedFromSkillId)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `all fragment contributor identities survive snapshots beyond 64 entries`() {
        val root = Files.createTempDirectory("amgai-large-skill-memory").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            val contributors = (0 until 300).map { "parent_route_$it" }.toSet()
            val original = LearnedSkillProgram(
                skillId = "fragment_many_parents",
                gameId = "genshin_impact",
                triggerSignature = 200L,
                steps = listOf(LearnedSkillStep(
                    action = ActionType.JUMP,
                    expectedStateSignature = 200L,
                    nextStateSignature = 201L
                )),
                accumulatedOutcome = 0.0,
                inheritedPriorOutcome = 3.0,
                evidenceCount = 0L,
                derivedFromComposition = true,
                derivedFromSkillId = "parent_route_0",
                contributingSkillIds = contributors
            )

            store.saveLearnedSkillPrograms(listOf(original))
            val restored = store.loadLearnedSkillPrograms().single()

            assertEquals(300, restored.contributingSkillIds.size)
            assertEquals(contributors, restored.contributingSkillIds)
        } finally {
            root.deleteRecursively()
        }
    }


    @Test
    fun `action outcome evidence beyond former limits survives reload and counters saturate`() {
        val root = Files.createTempDirectory("amgai-action-outcome-memory").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            val gameId = "genshin_impact"
            repeat(70) { index ->
                store.recordActionOutcome(
                    gameId = gameId,
                    actionName = "ACTION_$index",
                    measuredReward = 0.25,
                    stateChanged = true
                )
            }
            val transitions = (0 until 300).map { index ->
                "zone_$index" to "state_$index"
            }
            store.recordActionOutcome(
                gameId = gameId,
                actionName = "ACTION_TRANSITIONS",
                measuredReward = 0.5,
                stateChanged = false,
                sceneTransitions = transitions
            )

            val profile = store.loadOrCreateProfile(gameId)
            profile.actionOutcomeSamples["ACTION_SATURATE"] = Long.MAX_VALUE
            profile.actionOutcomeStateChanges["ACTION_SATURATE"] = Long.MAX_VALUE
            profile.actionSceneTransitions["ACTION_SATURATE.zone.state"] = Long.MAX_VALUE
            store.recordActionOutcome(
                gameId = gameId,
                actionName = "ACTION_SATURATE",
                measuredReward = 0.1,
                stateChanged = true,
                sceneTransitions = listOf("zone" to "state")
            )

            val restored = ExperienceMemoryStore(root).loadOrCreateProfile(gameId)
            assertEquals(72, restored.actionOutcomeSamples.size)
            assertEquals(71, restored.actionOutcomeStateChanges.size)
            assertEquals(301, restored.actionSceneTransitions.size)
            assertEquals(1L, restored.actionOutcomeSamples["ACTION_0"])
            assertEquals(1L, restored.actionOutcomeSamples["ACTION_69"])
            assertEquals(1L, restored.actionSceneTransitions["ACTION_TRANSITIONS.zone_299.state_299"])
            assertEquals(Long.MAX_VALUE, restored.actionOutcomeSamples["ACTION_SATURATE"])
            assertEquals(Long.MAX_VALUE, restored.actionOutcomeStateChanges["ACTION_SATURATE"])
            assertEquals(Long.MAX_VALUE, restored.actionSceneTransitions["ACTION_SATURATE.zone.state"])
        } finally {
            root.deleteRecursively()
        }
    }


    @Test
    fun `strategy mistake and route histories survive snapshots beyond former limits`() {
        val root = Files.createTempDirectory("amgai-profile-history").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            val original = store.loadOrCreateProfile("genshin_impact")
            original.learnedStrategies.addAll((0 until 100).map { "strategy_$it" })
            original.recordedMistakes.addAll((0 until 100).map { "mistake_$it" })
            original.discoveredRoutes.addAll((0 until 1200).map { "route_$it" })
            store.saveProfile(original)

            val restored = ExperienceMemoryStore(root).loadOrCreateProfile("genshin_impact")
            assertEquals(100, restored.learnedStrategies.size)
            assertEquals(100, restored.recordedMistakes.size)
            assertEquals(1200, restored.discoveredRoutes.size)
            assertEquals("strategy_0", restored.learnedStrategies.first())
            assertEquals("mistake_0", restored.recordedMistakes.first())
            assertEquals("route_0", restored.discoveredRoutes.first())
            assertEquals("route_1199", restored.discoveredRoutes.last())
        } finally {
            root.deleteRecursively()
        }
    }


    @Test
    fun `active session journal survives store recreation and clears atomically`() {
        val root = Files.createTempDirectory("amgai-active-session").toFile()
        try {
            val original = ActiveGameSessionSnapshot(
                gameId = "genshin_impact",
                pendingExtrinsicReward = 1.25,
                pendingIntrinsicReward = 0.75,
                pendingSteps = 19,
                pendingStuckEvents = 3,
                savedAtMs = 1_735_000_000_000L,
                sessionId = "session_recovery_19"
            )
            ExperienceMemoryStore(root).saveActiveSession(original)

            val restoredStore = ExperienceMemoryStore(root)
            val restored = restoredStore.loadActiveSession()
            assertEquals(original.gameId, restored?.gameId)
            assertEquals(original.pendingExtrinsicReward, restored?.pendingExtrinsicReward ?: 0.0, 1e-9)
            assertEquals(original.pendingIntrinsicReward, restored?.pendingIntrinsicReward ?: 0.0, 1e-9)
            assertEquals(original.pendingSteps, restored?.pendingSteps)
            assertEquals(original.pendingStuckEvents, restored?.pendingStuckEvents)
            assertEquals(original.savedAtMs, restored?.savedAtMs)
            assertEquals(original.sessionId, restored?.sessionId)

            restoredStore.saveActiveSession(null)
            assertEquals(null, ExperienceMemoryStore(root).loadActiveSession())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `corrupt active session journal is ignored without fabricating progress`() {
        val root = Files.createTempDirectory("amgai-corrupt-active-session").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            store.saveActiveSession(
                ActiveGameSessionSnapshot(
                    gameId = "genshin_impact",
                    pendingExtrinsicReward = 2.0,
                    pendingIntrinsicReward = 1.0,
                    pendingSteps = 4,
                    pendingStuckEvents = 0,
                    sessionId = "valid_session"
                )
            )
            val journal = root.resolve("shared/active_session.tsv")
            journal.writeText("genshin_impact\tnot-a-number\t1.0\t4\t0\t1735000000000\tbroken\n")

            assertEquals(null, ExperienceMemoryStore(root).loadActiveSession())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `episode retry with the same id commits metrics and ledger exactly once`() {
        val root = Files.createTempDirectory("amgai-episode-idempotency").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            val record = EpisodeRecord(
                timestampMs = 1_735_000_000_000L,
                gameId = "genshin_impact",
                episodeIndex = 7,
                totalReward = 2.5,
                extrinsicReward = 1.5,
                intrinsicReward = 1.0,
                explorationCoverage = 0.4f,
                enemiesDefeated = 2,
                itemsCollected = 3,
                puzzlesSolved = 1,
                stuckEvents = 0,
                steps = 12,
                loss = 0.02,
                weightDelta = 0.001,
                learningType = LearningEventType.EXPERIENCE_STORAGE,
                episodeId = "stable_episode_retry_7"
            )

            assertEquals(true, store.recordEpisode(record))
            assertEquals(true, store.recordEpisode(record))

            val restored = ExperienceMemoryStore(root).loadOrCreateProfile("genshin_impact")
            assertEquals(1, restored.episodesPlayed)
            assertEquals(2, restored.totalEnemiesDefeated)
            assertEquals(3, restored.totalItemsCollected)
            assertEquals(1, restored.totalPuzzlesSolved)
            assertEquals(2.5, restored.avgReward, 1e-9)

            val ledger = root.resolve("games/genshin_impact/episodes.tsv")
            assertEquals(2, ledger.readLines().size)
            assertEquals(1, ledger.readLines().count { it.endsWith(java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("stable_episode_retry_7".toByteArray(Charsets.UTF_8)) + "\tepisode-id-base64url-v1") })
            val audit = root.resolve("shared/learning_audit.tsv")
            assertEquals(1, audit.readLines().count { it.contains("episode_7_b64:" + java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("stable_episode_retry_7".toByteArray(Charsets.UTF_8))) })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `episode identifiers with delimiters and unicode remain idempotent`() {
        val root = Files.createTempDirectory("amgai-episode-special-id").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            val episodeId = "episode/one;\tمرحلة\n雪"
            val record = EpisodeRecord(
                timestampMs = 1_735_000_000_002L,
                gameId = "genshin_impact",
                episodeIndex = 9,
                totalReward = 3.5,
                extrinsicReward = 2.0,
                intrinsicReward = 1.5,
                explorationCoverage = 0.6f,
                enemiesDefeated = 1,
                itemsCollected = 2,
                puzzlesSolved = 0,
                stuckEvents = 0,
                steps = 15,
                loss = 0.01,
                weightDelta = 0.002,
                learningType = LearningEventType.EXPERIENCE_STORAGE,
                episodeId = episodeId
            )

            assertEquals(true, store.recordEpisode(record))
            assertEquals(true, store.recordEpisode(record))
            assertEquals(true, store.hasRecordedEpisode("genshin_impact", episodeId))

            val ledger = root.resolve("games/genshin_impact/episodes.tsv")
            assertEquals(2, ledger.readLines().size)
            val audit = root.resolve("shared/learning_audit.tsv")
            assertEquals(2, audit.readLines().size)
            val restored = ExperienceMemoryStore(root).loadOrCreateProfile("genshin_impact")
            assertEquals(1, restored.episodesPlayed)
            assertEquals(3.5, restored.avgReward, 1e-9)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `malformed episode rows do not block retries or inflate reconciled metrics`() {
        val root = Files.createTempDirectory("amgai-malformed-episode-ledger").toFile()
        try {
            val gameId = "genshin_impact"
            val episodeId = "stable_episode_after_torn_row"
            val ledger = root.resolve("games/$gameId/episodes.tsv")
            ledger.parentFile.mkdirs()
            ledger.writeText(
                "ts\tep\ttotalReward\textrinsic\tintrinsic\texplore\tenemies\titems\tpuzzles\tstuck\tsteps\tloss\twDelta\ttype\tepisodeId\n" +
                    "1735000000000\t7\tnot-a-number\t1.0\t0.5\t0.4\t2\t3\t1\t0\t12\t0.02\t0.001\tEXPERIENCE_STORAGE\t$episodeId\n"
            )
            val store = ExperienceMemoryStore(root)
            assertEquals(false, store.hasRecordedEpisode(gameId, episodeId))
            val record = EpisodeRecord(
                timestampMs = 1_735_000_000_001L,
                gameId = gameId,
                episodeIndex = 8,
                totalReward = 2.5,
                extrinsicReward = 1.5,
                intrinsicReward = 1.0,
                explorationCoverage = 0.4f,
                enemiesDefeated = 2,
                itemsCollected = 3,
                puzzlesSolved = 1,
                stuckEvents = 0,
                steps = 12,
                loss = 0.02,
                weightDelta = 0.001,
                learningType = LearningEventType.EXPERIENCE_STORAGE,
                episodeId = episodeId
            )

            assertEquals(true, store.recordEpisode(record))
            assertEquals(true, store.hasRecordedEpisode(gameId, episodeId))
            val restored = ExperienceMemoryStore(root).loadOrCreateProfile(gameId)
            assertEquals(1, restored.episodesPlayed)
            assertEquals(2.5, restored.avgReward, 1e-9)
            assertEquals(2, restored.totalEnemiesDefeated)
            assertEquals(3, restored.totalItemsCollected)
            assertEquals(1, restored.totalPuzzlesSolved)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `partially corrupt learned skill snapshot restores the complete backup generation`() {
        val root = Files.createTempDirectory("amgai-partial-skill-snapshot").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            fun program(id: String, trigger: Long) = LearnedSkillProgram(
                skillId = id,
                gameId = "genshin_impact",
                triggerSignature = trigger,
                steps = listOf(LearnedSkillStep(
                    action = ActionType.JUMP,
                    expectedStateSignature = trigger,
                    nextStateSignature = trigger + 1L
                )),
                accumulatedOutcome = 0.0
            )

            val original = program("known_good_generation", 10L)
            store.saveLearnedSkillPrograms(listOf(original))
            store.saveLearnedSkillPrograms(listOf(original, program("new_generation_entry", 20L)))

            val primary = root.resolve("shared/learned_programs.tsv")
            val rows = primary.readLines()
            assertEquals(2, rows.size)
            primary.writeText(rows.first() + "\nbroken\n")

            val recovered = ExperienceMemoryStore(root).loadLearnedSkillPrograms()
            assertEquals(listOf("known_good_generation"), recovered.map { it.skillId })
            assertEquals(listOf("known_good_generation"), primary.readLines().map { java.util.Base64.getUrlDecoder().decode(it.substringBefore('\t')).toString(Charsets.UTF_8) })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `unknown learned skill row columns reject the snapshot and restore backup`() {
        val root = Files.createTempDirectory("amgai-unknown-skill-columns").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            val stable = LearnedSkillProgram(
                skillId = "stable_generation",
                gameId = "genshin_impact",
                triggerSignature = 10L,
                steps = listOf(LearnedSkillStep(ActionType.JUMP)),
                accumulatedOutcome = 0.0
            )
            store.saveLearnedSkillPrograms(listOf(stable))
            store.saveLearnedSkillPrograms(listOf(stable.copy(skillId = "new_generation")))
            val primary = root.resolve("shared/learned_programs.tsv")
            primary.writeText(primary.readText().trimEnd() + "\tunknown-column\n")

            val recovered = ExperienceMemoryStore(root).loadLearnedSkillPrograms()

            assertEquals(listOf("stable_generation"), recovered.map { it.skillId })
            assertEquals(listOf("stable_generation"), primary.readLines().map { java.util.Base64.getUrlDecoder().decode(it.substringBefore('\t')).toString(Charsets.UTF_8) })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `unknown learned skill format marker rejects the snapshot and restores backup`() {
        val root = Files.createTempDirectory("amgai-unknown-skill-marker").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            val stable = LearnedSkillProgram(
                skillId = "stable_marker_generation",
                gameId = "genshin_impact",
                triggerSignature = 11L,
                steps = listOf(LearnedSkillStep(ActionType.JUMP)),
                accumulatedOutcome = 0.0
            )
            store.saveLearnedSkillPrograms(listOf(stable))
            store.saveLearnedSkillPrograms(listOf(stable.copy(skillId = "new_marker_generation")))
            val primary = root.resolve("shared/learned_programs.tsv")
            val fields = primary.readText().trimEnd().split('\t').toMutableList()
            fields[17] = "unknown-skill-format-v99"
            primary.writeText(fields.joinToString("\t"))

            val recovered = ExperienceMemoryStore(root).loadLearnedSkillPrograms()

            assertEquals(listOf("stable_marker_generation"), recovered.map { it.skillId })
            assertEquals(listOf("stable_marker_generation"), primary.readLines().map { java.util.Base64.getUrlDecoder().decode(it.substringBefore('\t')).toString(Charsets.UTF_8) })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `audit reader rejects unknown version markers and extra columns`() {
        val root = Files.createTempDirectory("amgai-audit-schema").toFile()
        try {
            val shared = root.resolve("shared")
            shared.mkdirs()
            val header = "ts\ttype\tgameId\tstep\twDelta\tloss\treward\tnote\tgameIdEncoding"
            val unknown = "100\tEXPERIENCE_STORAGE\tZ2FtZQ\t1\t0.0\t0.0\t0.0\tnote\taudit-game-id-base64url-v99"
            val extra = "101\tEXPERIENCE_STORAGE\tZ2FtZQ\t1\t0.0\t0.0\t0.0\tnote\textra\tignored"
            root.resolve("shared/learning_audit.tsv").writeText("$header\n$unknown\n$extra\n")

            assertTrue(ExperienceMemoryStore(root).readRecentAudit().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `audit summary counts only rows accepted by the strict reader`() {
        val root = Files.createTempDirectory("amgai-audit-summary-schema").toFile()
        try {
            val shared = root.resolve("shared")
            shared.mkdirs()
            val header = "ts\ttype\tgameId\tstep\twDelta\tloss\treward\tnote\tgameIdEncoding"
            val validLegacy = "100\tEXPERIENCE_STORAGE\tlegacy_game\t1\t0.0\t0.0\t1.0\tlegacy"
            val validVersioned = "101\tPOLICY_ADAPTATION\tZ2FtZQ\t2\t0.0\t0.0\t2.0\tversioned\taudit-game-id-base64url-v1"
            val unknownMarker = "102\tWEIGHT_TRAINING\tZ2FtZQ\t3\t0.0\t0.0\t3.0\tunknown\taudit-game-id-base64url-v99"
            val extraColumn = "103\tWEIGHT_TRAINING\tZ2FtZQ\t4\t0.0\t0.0\t4.0\textra\textra\tignored"
            root.resolve("shared/learning_audit.tsv").writeText(
                listOf(header, validLegacy, validVersioned, unknownMarker, extraColumn).joinToString("\n", postfix = "\n")
            )

            assertEquals(
                mapOf(
                    LearningEventType.EXPERIENCE_STORAGE to 1,
                    LearningEventType.POLICY_ADAPTATION to 1
                ),
                ExperienceMemoryStore(root).summaryCount()
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `episode audit recovery ignores unknown and extra-column rows`() {
        val root = Files.createTempDirectory("amgai-episode-audit-schema").toFile()
        try {
            val shared = root.resolve("shared")
            shared.mkdirs()
            val header = "ts\ttype\tgameId\tstep\twDelta\tloss\treward\tnote\tgameIdEncoding"
            val note = "episode_7_b64:c3RhYmxlX2VwaXNvZGVfcmV0cnlfNw"
            val unknown = "100\tEXPERIENCE_STORAGE\tZ2Vuc2hpbl9pbXBhY3Q\t7\t0.0\t0.0\t2.5\t$note\taudit-game-id-base64url-v99"
            val extra = "101\tEXPERIENCE_STORAGE\tZ2Vuc2hpbl9pbXBhY3Q\t7\t0.0\t0.0\t2.5\t$note\taudit-game-id-base64url-v1\textra"
            root.resolve("shared/learning_audit.tsv").writeText("$header\n$unknown\n$extra\n")

            val record = EpisodeRecord(
                timestampMs = 1_735_000_000_000L,
                gameId = "genshin_impact",
                episodeIndex = 7,
                totalReward = 2.5,
                extrinsicReward = 1.5,
                intrinsicReward = 1.0,
                explorationCoverage = 0.4f,
                enemiesDefeated = 2,
                itemsCollected = 3,
                puzzlesSolved = 1,
                stuckEvents = 0,
                steps = 12,
                loss = 0.02,
                weightDelta = 0.001,
                learningType = LearningEventType.EXPERIENCE_STORAGE,
                episodeId = "stable_episode_retry_7"
            )

            assertEquals(true, ExperienceMemoryStore(root).recordEpisode(record))
            assertEquals(4, root.resolve("shared/learning_audit.tsv").readLines().size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `audit game identifiers preserve delimiters and unicode while reading legacy rows`() {
        val root = Files.createTempDirectory("amgai-audit-game-identifiers").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            val gameId = "game/one;\t雪"
            assertTrue(store.recordEpisode(EpisodeRecord(
                timestampMs = 123L,
                gameId = gameId,
                episodeIndex = 4,
                totalReward = 1.5,
                extrinsicReward = 1.0,
                intrinsicReward = 0.5,
                explorationCoverage = 0.25f,
                enemiesDefeated = 0,
                itemsCollected = 0,
                puzzlesSolved = 0,
                stuckEvents = 0,
                steps = 1,
                loss = 0.5,
                weightDelta = 0.25,
                learningType = LearningEventType.EXPERIENCE_STORAGE,
                episodeId = "audit-game-id-roundtrip"
            )))
            val restored = store.readRecentAudit().single()
            assertEquals(gameId, restored.gameId)
            assertEquals("audit-game-id-base64url-v1", root.resolve("shared/learning_audit.tsv").readLines().last().split('\t').last())

            val legacyRoot = Files.createTempDirectory("amgai-audit-legacy-game-id").toFile()
            try {
                legacyRoot.resolve("shared").mkdirs()
                legacyRoot.resolve("shared/learning_audit.tsv").writeText(
                    "ts\ttype\tgameId\tstep\twDelta\tloss\treward\tnote\n" +
                        "123\tEXPERIENCE_STORAGE\tlegacy_game\t4\t0.25\t0.5\t1.5\tlegacy\n"
                )
                assertEquals("legacy_game", ExperienceMemoryStore(legacyRoot).readRecentAudit().single().gameId)
            } finally {
                legacyRoot.deleteRecursively()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `profile text lists preserve delimiters and unicode across reload`() {
        val root = Files.createTempDirectory("amgai-profile-text-lists").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            val profile = store.loadOrCreateProfile("genshin_impact")
            profile.learnedStrategies.add("route|north;雪")
            profile.recordedMistakes.add("jump\tfailed|again")
            profile.discoveredRoutes.add("cave\nwest|upper")
            store.saveProfile(profile)

            val reloaded = ExperienceMemoryStore(root).loadOrCreateProfile("genshin_impact")
            assertEquals(profile.learnedStrategies, reloaded.learnedStrategies)
            assertEquals(profile.recordedMistakes, reloaded.recordedMistakes)
            assertEquals(profile.discoveredRoutes, reloaded.discoveredRoutes)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `malformed encoded profile lists restore the previous complete snapshot`() {
        val root = Files.createTempDirectory("amgai-profile-list-backup").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            val profile = store.loadOrCreateProfile("genshin_impact")
            profile.learnedStrategies.add("stable|strategy")
            store.saveProfile(profile)

            profile.learnedStrategies.add("new_strategy")
            store.saveProfile(profile)

            val primary = root.resolve("games/genshin_impact/profile.properties")
            val corrupted = primary.readText().replace(
                Regex("strategies=.*"),
                "strategies=%%%INVALID%%%"
            )
            primary.writeText(corrupted)

            val restored = ExperienceMemoryStore(root).loadOrCreateProfile("genshin_impact")
            assertEquals(listOf("stable|strategy"), restored.learnedStrategies)
            assertEquals("stable|strategy", restored.learnedStrategies.single())
            assertEquals("base64url-list-v1", primary.readLines()
                .first { it.startsWith("profileTextListsEncoding=") }.substringAfter('='))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `versioned persistent identifiers reject invalid UTF-8`() {
        val root = Files.createTempDirectory("amgai-invalid-identifier-utf8").toFile()
        try {
            val invalidUtf8 = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(byteArrayOf(0xC3.toByte(), 0x28))
            val shared = root.resolve("shared")
            shared.mkdirs()

            // Versioned audit rows with malformed UTF-8 identifiers are ignored.
            root.resolve("shared/learning_audit.tsv").writeText(
                "ts\ttype\tgameId\tstep\twDelta\tloss\treward\tnote\tgameIdEncoding\n" +
                    "1\tEXPERIENCE_STORAGE\t$invalidUtf8\t1\t0.0\t0.0\t0.0\tbad\taudit-game-id-base64url-v1\n"
            )
            assertTrue(ExperienceMemoryStore(root).readRecentAudit().isEmpty())

            // Shared-skill rows remain opaque rather than being decoded with replacement chars.
            root.resolve("shared/skills.tsv").writeText(
                "$invalidUtf8\tname\tZ2FtZQ\t0.5\t1\tshared-skill-ids-base64url-v1\n"
            )
            assertEquals(emptyList<SharedSkillDescriptor>(), ExperienceMemoryStore(root).loadSharedSkills())

            // A malformed session ID must not be restored as a different replacement-character ID.
            root.resolve("shared/active_session.tsv").writeText(
                "v2\tb64:$invalidUtf8\t0.5\t0.25\t1\t0\t123\tb64:c2Vzc2lvbg\n"
            )
            assertEquals(null, ExperienceMemoryStore(root).loadActiveSession())

            // Invalid UTF-8 in a versioned skill ID invalidates the snapshot and restores its backup.
            val store = ExperienceMemoryStore(root)
            val stable = LearnedSkillProgram(
                skillId = "stable_utf8_generation",
                gameId = "genshin_impact",
                triggerSignature = 11L,
                steps = listOf(LearnedSkillStep(ActionType.JUMP)),
                accumulatedOutcome = 0.0
            )
            store.saveLearnedSkillPrograms(listOf(stable))
            store.saveLearnedSkillPrograms(listOf(stable.copy(skillId = "new_utf8_generation")))
            val programs = root.resolve("shared/learned_programs.tsv")
            val fields = programs.readText().trimEnd().split('\t').toMutableList()
            fields[0] = invalidUtf8
            programs.writeText(fields.joinToString("\t"))
            assertEquals(
                listOf("stable_utf8_generation"),
                ExperienceMemoryStore(root).loadLearnedSkillPrograms().map { it.skillId }
            )

            // Malformed encoded episode IDs are not accepted as complete ledger rows.
            val gameDir = root.resolve("games/genshin_impact")
            gameDir.mkdirs()
            val episodeHeader = "ts\tep\ttotalReward\textrinsic\tintrinsic\texplore\tenemies\titems\tpuzzles\tstuck\tsteps\tloss\twDelta\ttype\tepisodeId\tepisodeIdEncoding"
            val episodeRow = listOf(
                "1", "1", "1.0", "0.5", "0.5", "0.2", "0", "0", "0", "0",
                "1", "0.01", "0.01", "EXPERIENCE_STORAGE", invalidUtf8, "episode-id-base64url-v1"
            ).joinToString("\t")
            gameDir.resolve("episodes.tsv").writeText("$episodeHeader\n$episodeRow\n")
            assertEquals(false, ExperienceMemoryStore(root).hasRecordedEpisode("genshin_impact", "anything"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `invalid utf8 in encoded profile lists restores the previous complete snapshot`() {
        val root = Files.createTempDirectory("amgai-profile-list-utf8-backup").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            val profile = store.loadOrCreateProfile("genshin_impact")
            profile.learnedStrategies.add("stable|strategy")
            store.saveProfile(profile)

            profile.learnedStrategies.add("new_strategy")
            store.saveProfile(profile)

            val primary = root.resolve("games/genshin_impact/profile.properties")
            val invalidUtf8 = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(byteArrayOf(0xC3.toByte(), 0x28))
            primary.writeText(primary.readText().replace(
                Regex("strategies=.*"),
                "strategies=$invalidUtf8"
            ))

            val restored = ExperienceMemoryStore(root).loadOrCreateProfile("genshin_impact")
            assertEquals(listOf("stable|strategy"), restored.learnedStrategies)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `profile snapshots cannot be loaded or backed up under another game ID`() {
        val root = Files.createTempDirectory("amgai-profile-identity").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            val source = store.loadOrCreateProfile("game_b")
            source.learnedStrategies.add("belongs_to_game_b")
            store.saveProfile(source)

            val targetDirectory = root.resolve("games/game_a")
            targetDirectory.mkdirs()
            targetDirectory.resolve("profile.properties").writeText(
                root.resolve("games/game_b/profile.properties").readText()
            )

            val isolatedStore = ExperienceMemoryStore(root)
            val target = isolatedStore.loadOrCreateProfile("game_a")
            assertEquals(emptyList<String>(), target.learnedStrategies)
            target.learnedStrategies.add("belongs_to_game_a")
            isolatedStore.saveProfile(target)

            assertEquals(
                false,
                targetDirectory.resolve("profile.properties.bak").exists()
            )
            assertEquals(
                listOf("belongs_to_game_a"),
                ExperienceMemoryStore(root).loadOrCreateProfile("game_a").learnedStrategies
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `partially corrupt profile restores the previous complete profile snapshot`() {
        val root = Files.createTempDirectory("amgai-profile-backup").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            val profile = store.loadOrCreateProfile("genshin_impact")
            profile.learnedStrategies.add("stable_strategy")
            profile.discoveredRoutes.add("stable_route")
            store.saveProfile(profile)

            profile.learnedStrategies.add("new_strategy")
            profile.discoveredRoutes.add("new_route")
            store.saveProfile(profile)

            val primary = root.resolve("games/genshin_impact/profile.properties")
            primary.writeText("gameId=genshin_impact\nepisodesPlayed=broken\n")

            val restored = ExperienceMemoryStore(root).loadOrCreateProfile("genshin_impact")
            assertEquals(listOf("stable_strategy"), restored.learnedStrategies)
            assertEquals(listOf("stable_route"), restored.discoveredRoutes)
            assertEquals("stable_strategy", java.util.Base64.getUrlDecoder().decode(primary.readLines()
                .first { it.startsWith("strategies=") }.substringAfter('=')).toString(Charsets.UTF_8))

            val reloaded = ExperienceMemoryStore(root).loadOrCreateProfile("genshin_impact")
            assertEquals(listOf("stable_strategy"), reloaded.learnedStrategies)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `game identifiers that sanitize identically keep isolated memory folders`() {
        val root = Files.createTempDirectory("amgai-game-id-isolation").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            val slashId = "game/one"
            val underscoreId = "game_one"

            val slashProfile = store.loadOrCreateProfile(slashId)
            slashProfile.learnedStrategies.add("slash_game_strategy")
            store.saveProfile(slashProfile)

            val underscoreProfile = store.loadOrCreateProfile(underscoreId)
            underscoreProfile.learnedStrategies.add("underscore_game_strategy")
            store.saveProfile(underscoreProfile)

            val reloaded = ExperienceMemoryStore(root)
            assertEquals(listOf("slash_game_strategy"), reloaded.loadOrCreateProfile(slashId).learnedStrategies)
            assertEquals(listOf("underscore_game_strategy"), reloaded.loadOrCreateProfile(underscoreId).learnedStrategies)
            assertEquals(false, reloaded.gameDir(slashId).canonicalPath == reloaded.gameDir(underscoreId).canonicalPath)
            assertEquals(setOf(slashId, underscoreId), reloaded.listKnownGames().toSet())
        } finally {
            root.deleteRecursively()
        }
    }


    @Test
    fun `game discovery tolerates malformed encoded profile IDs`() {
        val root = Files.createTempDirectory("amgai-malformed-profile-id").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            val profile = store.loadOrCreateProfile("game/with/slashes")
            store.saveProfile(profile)
            val directory = store.gameDir(profile.gameId)
            val profileFile = directory.resolve("profile.properties")
            profileFile.writeText(
                profileFile.readText().replaceFirst(Regex("(?m)^gameId=.*$"), "gameId=%%%")
            )

            assertEquals(listOf(directory.name), store.listKnownGames())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `encoded profile ownership survives legacy folder migration`() {
        val root = Files.createTempDirectory("amgai-profile-owner-migration").toFile()
        try {
            val gameId = "game/one"
            val store = ExperienceMemoryStore(root)
            val profile = store.loadOrCreateProfile(gameId)
            profile.learnedStrategies.add("preserved_strategy")
            store.saveProfile(profile)

            val encodedDirectory = store.gameDir(gameId)
            val legacyDirectory = root.resolve("games/game_one")
            assertEquals(true, encodedDirectory.renameTo(legacyDirectory))

            val migrated = ExperienceMemoryStore(root)
            assertEquals(listOf("preserved_strategy"),
                migrated.loadOrCreateProfile(gameId).learnedStrategies)
            assertEquals(true, migrated.gameDir(gameId).isDirectory)
            assertEquals(false, legacyDirectory.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `pending policy journal rejects invalid actions and non-finite scalars`() {
        val root = Files.createTempDirectory("amgai-invalid-pending-policy").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            fun transition(actionIndex: Int, logProb: Float) = Transition(
                obs = NetworkObservation(floatArrayOf(0.1f), floatArrayOf(0.2f)),
                actionIndex = actionIndex,
                logProb = logProb,
                continuousAction = floatArrayOf(0.0f),
                value = 0.0f,
                extrinsicReward = 0.0f,
                intrinsicReward = 0.0f,
                done = false,
                nextObs = NetworkObservation(floatArrayOf(0.2f), floatArrayOf(0.3f)),
                hiddenIn = floatArrayOf(0.0f),
                behaviorProbs = FloatArray(ActionType.COUNT) { 1f / ActionType.COUNT },
                policyTemperature = 1.0f,
                continuousControlActive = false
            )

            assertEquals(true, runCatching {
                store.savePendingTransitions("genshin_impact", 0L, listOf(transition(ActionType.COUNT, -0.1f)))
            }.isFailure)
            assertEquals(true, runCatching {
                store.savePendingTransitions("genshin_impact", 0L, listOf(transition(ActionType.JUMP.index, Float.NaN)))
            }.isFailure)
            val negativeProbability = transition(ActionType.JUMP.index, -0.1f).copy(
                behaviorProbs = FloatArray(ActionType.COUNT) { if (it == 0) -0.1f else 1f }
            )
            assertEquals(true, runCatching {
                store.savePendingTransitions("genshin_impact", 0L, listOf(negativeProbability))
            }.isFailure)
            val emptyProbabilityMass = transition(ActionType.JUMP.index, -0.1f).copy(
                behaviorProbs = FloatArray(ActionType.COUNT)
            )
            assertEquals(true, runCatching {
                store.savePendingTransitions("genshin_impact", 0L, listOf(emptyProbabilityMass))
            }.isFailure)
            assertEquals(null, store.loadPendingTransitions("genshin_impact"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `active session journal round trips game identifiers with delimiters and unicode`() {
        val root = Files.createTempDirectory("amgai-active-session-encoded").toFile()
        try {
            val original = ActiveGameSessionSnapshot(
                gameId = "game|one\tمرحلة\nsecond",
                pendingExtrinsicReward = 0.5,
                pendingIntrinsicReward = 0.25,
                pendingSteps = 7,
                pendingStuckEvents = 1,
                savedAtMs = 1_735_000_000_001L,
                sessionId = "session|two\tمرحلة"
            )
            ExperienceMemoryStore(root).saveActiveSession(original)
            val restored = ExperienceMemoryStore(root).loadActiveSession()
            assertEquals(original, restored)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `episode counters saturate instead of wrapping during recording and recovery`() {
        val root = Files.createTempDirectory("amgai-episode-counter-saturation").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            fun record(id: String, index: Int, count: Int) = EpisodeRecord(
                timestampMs = 1_735_000_000_000L + index,
                gameId = "genshin_impact",
                episodeIndex = index,
                totalReward = 1.0,
                extrinsicReward = 1.0,
                intrinsicReward = 0.0,
                explorationCoverage = 0.5f,
                enemiesDefeated = count,
                itemsCollected = count,
                puzzlesSolved = count,
                stuckEvents = 0,
                steps = 1,
                loss = 0.0,
                weightDelta = 0.0,
                learningType = LearningEventType.EXPERIENCE_STORAGE,
                episodeId = id
            )

            assertEquals(true, store.recordEpisode(record("counter-max", 1, Int.MAX_VALUE)))
            assertEquals(true, store.recordEpisode(record("counter-next", 2, 1)))

            val restored = ExperienceMemoryStore(root).loadOrCreateProfile("genshin_impact")
            assertEquals(2, restored.episodesPlayed)
            assertEquals(Int.MAX_VALUE, restored.totalEnemiesDefeated)
            assertEquals(Int.MAX_VALUE, restored.totalItemsCollected)
            assertEquals(Int.MAX_VALUE, restored.totalPuzzlesSolved)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `episode reward averages stay finite for extreme finite rewards and saturated counts`() {
        val root = Files.createTempDirectory("amgai-extreme-episode-average").toFile()
        try {
            val store = ExperienceMemoryStore(root)
            fun record(id: String, reward: Double, index: Int) = EpisodeRecord(
                timestampMs = 1_735_000_000_100L + index,
                gameId = "genshin_impact",
                episodeIndex = index,
                totalReward = reward,
                extrinsicReward = reward,
                intrinsicReward = 0.0,
                explorationCoverage = 0.5f,
                enemiesDefeated = 0,
                itemsCollected = 0,
                puzzlesSolved = 0,
                stuckEvents = 0,
                steps = 1,
                loss = 0.0,
                weightDelta = 0.0,
                learningType = LearningEventType.EXPERIENCE_STORAGE,
                episodeId = id
            )

            val positive = record("extreme_positive", Double.MAX_VALUE, 1)
            val negative = record("extreme_negative", -Double.MAX_VALUE, 2)
            assertEquals(true, store.recordEpisode(positive))
            assertEquals(true, store.recordEpisode(negative))
            // An idempotent retry rebuilds the derived average from the durable ledger.
            assertEquals(true, store.recordEpisode(positive))

            val reconciled = ExperienceMemoryStore(root).loadOrCreateProfile("genshin_impact")
            assertEquals(true, reconciled.avgReward.isFinite())
            assertEquals(0.0, reconciled.avgReward, 1e292)

            val saturatedStore = ExperienceMemoryStore(root)
            val saturated = saturatedStore.loadOrCreateProfile("genshin_impact")
            saturated.episodesPlayed = Int.MAX_VALUE
            saturated.avgReward = Double.MAX_VALUE
            saturatedStore.saveProfile(saturated)
            assertEquals(true, saturatedStore.recordEpisode(record("after_counter_saturation", -Double.MAX_VALUE, 3)))

            val restoredSaturated = ExperienceMemoryStore(root).loadOrCreateProfile("genshin_impact")
            assertEquals(Int.MAX_VALUE, restoredSaturated.episodesPlayed)
            assertEquals(true, restoredSaturated.avgReward.isFinite())
            assertEquals(true, restoredSaturated.avgReward >= -Double.MAX_VALUE && restoredSaturated.avgReward <= Double.MAX_VALUE)
        } finally {
            root.deleteRecursively()
        }
    }
}
