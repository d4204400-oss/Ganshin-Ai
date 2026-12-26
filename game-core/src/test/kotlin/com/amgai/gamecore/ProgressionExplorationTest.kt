package com.amgai.gamecore

import com.amgai.aicore.ActionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressionExplorationTest {

    @Test
    fun approachMovementPreferenceEasesForwardPressureAsProgressImproves() {
        val noProgress = approachMovementPreference(0f, 0.001f, 0.02f)
        val progressing = approachMovementPreference(0.25f, 0.001f, 0.02f)
        val nearTarget = approachMovementPreference(0.25f, 0.018f, 0.02f)
        assertTrue(noProgress > progressing)
        assertTrue(progressing > nearTarget)
        assertTrue(nearTarget >= 0.06f)
    }

    @Test
    fun approachMovementPreferenceHandlesInvalidMeasurementsWithoutNonFiniteBias() {
        val value = approachMovementPreference(Float.NaN, Float.NaN, Float.NaN)
        assertTrue(value.isFinite())
        assertTrue(value >= 0.06f)
        assertTrue(value <= 0.28f)
    }

    @Test
    fun stalledApproachPreferenceWaitsForRepeatedEvidenceAndThenGrowsSoftly() {
        assertEquals(0f, stalledApproachPreference(0), 0.0001f)
        assertEquals(0f, stalledApproachPreference(2), 0.0001f)
        val initial = stalledApproachPreference(3)
        val sustained = stalledApproachPreference(6)
        assertTrue(initial > 0f)
        assertTrue(sustained > initial)
        assertTrue(sustained <= 0.12f)
    }

    @Test
    fun lateralAlignmentPreferenceFavorsTargetSideAndFadesNearRange() {
        val left = lateralAlignmentPreference(-0.30f, 0.001f, 0.02f)
        val right = lateralAlignmentPreference(0.30f, 0.001f, 0.02f)
        val near = lateralAlignmentPreference(0.30f, 0.019f, 0.02f)
        val centered = lateralAlignmentPreference(0.02f, 0.001f, 0.02f)
        assertTrue(left > 0f)
        assertTrue(right > 0f)
        assertTrue(kotlin.math.abs(left - right) < 0.0001f)
        assertTrue(right > near)
        assertEquals(0f, centered, 0.0001f)
    }

    @Test
    fun lateralAlignmentPreferenceIgnoresInvalidMeasurements() {
        assertEquals(0f, lateralAlignmentPreference(Float.NaN, 0.01f, 0.02f), 0.0001f)
        assertEquals(0f, lateralAlignmentPreference(0.4f, 0.01f, Float.NaN), 0.0001f)
    }

    @Test
    fun stableTargetSelectionRetainsPreviousTrackWithinHysteresis() {
        val previous = EntityTrack(
            id = 7L,
            box = NormalizedBox(0.43f, 0.42f, 0.12f, 0.12f, "enemy_candidate", 0.9f),
            ageFrames = 4,
            missedFrames = 0
        )
        val slightlyCloser = EntityTrack(
            id = 8L,
            box = NormalizedBox(0.46f, 0.42f, 0.12f, 0.12f, "enemy_candidate", 0.9f),
            ageFrames = 3,
            missedFrames = 0
        )
        val selected = chooseStableTarget(
            listOf(previous, slightlyCloser), 7L,
            preferenceRank = { 0 },
            centerDistance = { kotlin.math.abs(it.box.centerX - 0.5f) },
            hysteresis = 0.10f
        )
        assertEquals(7L, selected?.id)
    }

    @Test
    fun stableTargetSelectionSwitchesWhenPreviousTrackIsMissingOrLowerPriority() {
        val previous = EntityTrack(
            7L, NormalizedBox(0.40f, 0.4f, 0.1f, 0.1f, "salient_object", 0.9f), 4, 0
        )
        val preferred = EntityTrack(
            8L, NormalizedBox(0.48f, 0.4f, 0.1f, 0.1f, "resource_candidate", 0.9f), 3, 0
        )
        val byPriority = chooseStableTarget(
            listOf(previous, preferred), 7L,
            preferenceRank = { if (it.id == 8L) 0 else 1 },
            centerDistance = { kotlin.math.abs(it.box.centerX - 0.5f) }
        )
        assertEquals(8L, byPriority?.id)
        val byLoss = chooseStableTarget(
            listOf(preferred), 7L,
            preferenceRank = { 0 },
            centerDistance = { kotlin.math.abs(it.box.centerX - 0.5f) }
        )
        assertEquals(8L, byLoss?.id)
    }

    @Test
    fun targetScaleNormalizationCancelsSharedCameraZoom() {
        val before = normalizedApparentTargetScale(
            targetArea = 0.08f,
            referenceAreas = listOf(0.04f, 0.05f, 0.06f)
        )!!
        val afterSharedZoom = normalizedApparentTargetScale(
            targetArea = 0.16f,
            referenceAreas = listOf(0.08f, 0.10f, 0.12f)
        )!!
        val targetApproach = normalizedApparentTargetScale(
            targetArea = 0.16f,
            referenceAreas = listOf(0.04f, 0.05f, 0.06f)
        )!!

        assertEquals(before, afterSharedZoom, 1e-6f)
        assertTrue(targetApproach > before)
    }

    @Test
    fun targetScaleNormalizationNeedsMultipleStableLandmarks() {
        assertNull(normalizedApparentTargetScale(0.08f, listOf(0.04f)))
        assertNull(normalizedApparentTargetScale(Float.NaN, listOf(0.04f, 0.05f)))
    }


    @Test
    fun objectiveRequiresTwoDistinctOcrFramesBeforeInfluencingPolicy() {
        val coordinator = ProgressionExplorationCoordinator()
        val line = RecognizedText(
            "Defeat the nearby enemies",
            NormalizedBox(0.04f, 0.12f, 0.42f, 0.05f, "recognized_text", 0.96f),
            0.96f
        )

        val first = coordinator.observe(listOf(line), 1_000L, null, null)
        assertNull(first.activeObjective)

        val confirmed = coordinator.observe(listOf(line), 2_200L, null, null)
        assertEquals(QuestObjectiveKind.DEFEAT, confirmed.activeObjective)
        assertTrue(confirmed.objectiveConfidence >= 0.68f)
        assertTrue(confirmed.actionBias[ActionType.EXPLORE_BURST.index] > 0f)
    }

    @Test
    fun duplicateOrSeparatedOcrBlocksDoNotFakeRepeatedObjectiveFrames() {
        val coordinator = ProgressionExplorationCoordinator()
        val line = RecognizedText(
            "Defeat the nearby enemies",
            NormalizedBox(0.04f, 0.12f, 0.42f, 0.05f, "recognized_text", 0.96f),
            0.96f
        )

        // Duplicate OCR blocks in one capture are still only one observation.
        val duplicateFrame = coordinator.observe(listOf(line, line), 1_000L, null, null)
        assertNull(duplicateFrame.activeObjective)

        // A missing prompt breaks the confirmation streak.
        coordinator.observe(emptyList(), 2_200L, null, null)
        val reappeared = coordinator.observe(listOf(line), 3_400L, null, null)
        assertNull(reappeared.activeObjective)

        val confirmed = coordinator.observe(listOf(line), 4_600L, null, null)
        assertEquals(QuestObjectiveKind.DEFEAT, confirmed.activeObjective)
    }

    @Test
    fun confirmedQuestProgressRestoresFromPersistentMarkers() {
        val first = ProgressionExplorationCoordinator()
        val line = RecognizedText(
            "Collect 2/5 materials",
            NormalizedBox(0.04f, 0.12f, 0.42f, 0.05f, "recognized_text", 0.96f),
            0.96f
        )
        first.observe(listOf(line), 1_000L, null, null)
        first.observe(listOf(line), 2_200L, null, null)
        val confirmed = first.observe(listOf(line), 3_400L, null, null)
        assertEquals(QuestObjectiveKind.COLLECT, confirmed.activeObjective)
        assertEquals(QuestProgressSnapshot(2, 5), confirmed.objectiveProgress)

        val persistedMarkers = first.drainNewQuestMarkers()
        assertTrue(persistedMarkers.any { it.contains(":progress:") })

        val restored = ProgressionExplorationCoordinator()
        restored.restore(persistedMarkers, emptyList())
        assertEquals(QuestObjectiveKind.COLLECT, restored.guidance().activeObjective)
        assertEquals(QuestProgressSnapshot(2, 5), restored.guidance().objectiveProgress)

        // The first post-restart OCR sample must not erase the restored stable value.
        val resumed = restored.observe(listOf(line), 4_600L, null, null)
        assertEquals(QuestProgressSnapshot(2, 5), resumed.objectiveProgress)
    }

    @Test
    fun completionCueClearsPreviouslyConfirmedObjective() {
        val coordinator = ProgressionExplorationCoordinator()
        val objective = RecognizedText(
            "Go to the statue",
            NormalizedBox(0.04f, 0.12f, 0.42f, 0.05f, "recognized_text", 0.96f),
            0.96f
        )
        coordinator.observe(listOf(objective), 1_000L, null, null)
        coordinator.observe(listOf(objective), 2_200L, null, null)
        assertEquals(QuestObjectiveKind.NAVIGATE, coordinator.guidance().activeObjective)

        val completed = RecognizedText(
            "Quest completed",
            NormalizedBox(0.30f, 0.20f, 0.32f, 0.05f, "recognized_text", 0.96f),
            0.96f
        )
        val next = coordinator.observe(listOf(completed), 3_400L, null, null)
        assertNull(next.activeObjective)
        assertTrue(coordinator.drainNewQuestMarkers().any { it.contains("observed_completion") })
    }

    @Test
    fun rankLockedRegionBecomesPrerequisiteInsteadOfRepeatedInteraction() {
        val coordinator = ProgressionExplorationCoordinator()
        val line = RecognizedText(
            "Adventure Rank 20 required to unlock this region",
            NormalizedBox(0.10f, 0.20f, 0.70f, 0.06f, "recognized_text", 0.95f),
            0.95f
        )
        coordinator.observe(listOf(line), 1_000L, null, null)
        val guidance = coordinator.observe(listOf(line), 2_200L, null, null)

        assertEquals(QuestObjectiveKind.PREREQUISITE, guidance.activeObjective)
        assertTrue(guidance.actionBias[ActionType.EXPLORE_BURST.index] > 0f)
        assertEquals(0f, guidance.actionBias[ActionType.INTERACT.index], 1e-6f)
    }

    @Test
    fun confirmedQuestObjectiveCanResumeFromPersistentMarkers() {
        val first = ProgressionExplorationCoordinator()
        val line = RecognizedText(
            "Collect the materials",
            NormalizedBox(0.04f, 0.12f, 0.42f, 0.05f, "recognized_text", 0.96f),
            0.96f
        )
        first.observe(listOf(line), 1_000L, null, null)
        first.observe(listOf(line), 2_200L, null, null)
        val saved = first.drainNewQuestMarkers()

        val restored = ProgressionExplorationCoordinator()
        restored.restore(saved, emptyList())
        assertEquals(QuestObjectiveKind.COLLECT, restored.guidance().activeObjective)
    }

    @Test
    fun explorationMemoryRestoresVisualSignaturesAndLandmarkLabels() {
        val first = ProgressionExplorationCoordinator()
        val frame = FrameBuffer(24, 16, IntArray(24 * 16))
        val scene = SceneAnalyzer().analyze(frame)
        first.observe(emptyList(), 0L, scene, 123456L)
        val worldMarkers = first.drainNewWorldMarkers()
        assertTrue(worldMarkers.any { it.endsWith("123456") })

        val restored = ProgressionExplorationCoordinator()
        restored.restore(emptyList(), worldMarkers)
        restored.observe(emptyList(), 0L, null, 123456L)
        assertTrue(restored.drainNewWorldMarkers().isEmpty())
    }

    @Test
    fun visibleLandmarkProducesDirectionalCameraGuidance() {
        val coordinator = ProgressionExplorationCoordinator()
        val frame = FrameBuffer(24, 16, IntArray(24 * 16))
        val scene = SceneAnalyzer().analyze(frame).copy(
            trackedEntities = listOf(
                EntityTrack(
                    id = 3L,
                    box = NormalizedBox(0.72f, 0.38f, 0.12f, 0.12f, "chest_or_reward", 0.60f),
                    ageFrames = 3,
                    missedFrames = 0
                )
            )
        )

        coordinator.observe(emptyList(), 0L, scene, null)
        assertTrue(coordinator.guidance().actionBias[ActionType.CAM_RIGHT.index] > 0f)
    }

    @Test
    fun offCenterTargetSuggestsLateralMovementAlongsideCameraAlignment() {
        fun guidanceFor(centerX: Float): GameplayGuidance {
            val coordinator = ProgressionExplorationCoordinator()
            val frame = FrameBuffer(24, 16, IntArray(24 * 16))
            val scene = SceneAnalyzer().analyze(frame).copy(
                trackedEntities = listOf(
                    EntityTrack(
                        id = 88L,
                        box = NormalizedBox(centerX - 0.06f, 0.44f, 0.12f, 0.12f, "chest_or_reward", 0.72f),
                        ageFrames = 3,
                        missedFrames = 0
                    )
                )
            )
            coordinator.observe(emptyList(), 0L, scene, null)
            return coordinator.guidance()
        }

        val rightTarget = guidanceFor(0.78f)
        val leftTarget = guidanceFor(0.22f)
        assertTrue(rightTarget.actionBias[ActionType.CAM_RIGHT.index] > 0f)
        assertTrue(rightTarget.actionBias[ActionType.MOVE_EAST.index] > 0f)
        assertTrue(leftTarget.actionBias[ActionType.CAM_LEFT.index] > 0f)
        assertTrue(leftTarget.actionBias[ActionType.MOVE_WEST.index] > 0f)
    }

    @Test
    fun visibleLandmarkProducesVerticalCameraGuidance() {
        fun guidanceFor(centerY: Float): GameplayGuidance {
            val coordinator = ProgressionExplorationCoordinator()
            val frame = FrameBuffer(24, 16, IntArray(24 * 16))
            val scene = SceneAnalyzer().analyze(frame).copy(
                trackedEntities = listOf(
                    EntityTrack(
                        id = 31L,
                        box = NormalizedBox(0.44f, centerY, 0.12f, 0.12f, "chest_or_reward", 0.72f),
                        ageFrames = 3,
                        missedFrames = 0
                    )
                )
            )
            coordinator.observe(emptyList(), 0L, scene, null)
            return coordinator.guidance()
        }

        val lowerTarget = guidanceFor(0.74f)
        val upperTarget = guidanceFor(0.18f)
        assertTrue(lowerTarget.actionBias[ActionType.CAM_DOWN.index] > 0f)
        assertTrue(upperTarget.actionBias[ActionType.CAM_UP.index] > 0f)
    }

    @Test
    fun resourceGatheringPhrasesBecomeCollectionObjectivesAfterRepeatedFrames() {
        val coordinator = ProgressionExplorationCoordinator()
        val line = RecognizedText(
            "Harvest local specialties and collect crystal chunks",
            NormalizedBox(0.04f, 0.12f, 0.72f, 0.05f, "recognized_text", 0.96f),
            0.96f
        )

        coordinator.observe(listOf(line), 1_000L, null, null)
        val confirmed = coordinator.observe(listOf(line), 2_200L, null, null)

        assertEquals(QuestObjectiveKind.COLLECT, confirmed.activeObjective)
        assertEquals(0f, confirmed.actionBias[ActionType.INTERACT.index], 1e-6f)
        assertEquals("resource_objective", HudTextInterpreter.classify(line.text))
    }

    @Test
    fun entityTrackerRequiresSustainedMotionBeforePromotingBlueActor() {
        val tracker = SceneEntityTracker()
        fun detection(x: Float) = NormalizedBox(
            x = x, y = 0.30f, w = 0.08f, h = 0.08f,
            label = "blue_actor_candidate", confidence = 0.52f
        )

        tracker.update(listOf(detection(0.20f)))
        val firstMove = tracker.update(listOf(detection(0.24f))).single()
        assertEquals("blue_actor_candidate", firstMove.box.label)
        assertEquals(1, firstMove.motionEvidence)

        val secondMove = tracker.update(listOf(detection(0.28f))).single()
        assertEquals("blue_actor_candidate", secondMove.box.label)
        assertEquals(2, secondMove.motionEvidence)

        val thirdMove = tracker.update(listOf(detection(0.32f))).single()
        assertEquals("moving_actor_candidate", thirdMove.box.label)
        assertEquals(3, thirdMove.motionEvidence)
    }

    @Test
    fun entityTrackerDecaysMotionEvidenceWhenRegionBecomesStationary() {
        val tracker = SceneEntityTracker()
        fun detection(x: Float) = NormalizedBox(
            x = x, y = 0.30f, w = 0.08f, h = 0.08f,
            label = "blue_actor_candidate", confidence = 0.52f
        )

        tracker.update(listOf(detection(0.20f)))
        tracker.update(listOf(detection(0.24f)))
        tracker.update(listOf(detection(0.28f)))
        val stationary = tracker.update(listOf(detection(0.28f))).single()
        assertEquals(1, stationary.motionEvidence)
        assertEquals("blue_actor_candidate", stationary.box.label)
    }

    @Test
    fun interactionObjectiveDoesNotSpamWithoutAVisibleTrackedTarget() {
        val coordinator = ProgressionExplorationCoordinator()
        val line = RecognizedText(
            "Interact with the device",
            NormalizedBox(0.04f, 0.12f, 0.72f, 0.05f, "recognized_text", 0.96f),
            0.96f
        )
        coordinator.observe(listOf(line), 1_000L, null, null)
        val guidance = coordinator.observe(listOf(line), 2_200L, null, null)

        assertEquals(QuestObjectiveKind.INTERACT, guidance.activeObjective)
        assertEquals(0f, guidance.actionBias[ActionType.INTERACT.index], 1e-6f)
        assertTrue(guidance.actionBias[ActionType.MOVE_NORTH.index] > 0f)
    }

    @Test
    fun stationaryHostileColorProposalDoesNotTriggerCombatApproachBias() {
        val coordinator = ProgressionExplorationCoordinator()
        val line = RecognizedText(
            "Defeat the nearby enemies",
            NormalizedBox(0.04f, 0.12f, 0.42f, 0.05f, "recognized_text", 0.96f),
            0.96f
        )
        coordinator.observe(listOf(line), 1_000L, null, null)
        coordinator.observe(listOf(line), 2_200L, null, null)

        val frame = FrameBuffer(24, 16, IntArray(24 * 16))
        val stationaryScene = SceneAnalyzer().analyze(frame).copy(
            trackedEntities = listOf(
                EntityTrack(
                    id = 903L,
                    box = NormalizedBox(0.44f, 0.42f, 0.12f, 0.14f, "enemy_or_hazard", 0.90f),
                    ageFrames = 8,
                    missedFrames = 0,
                    motionEvidence = 0
                )
            )
        )
        val guidance = coordinator.observe(emptyList(), 3_400L, stationaryScene, null)
        assertEquals(0.06f, guidance.actionBias[ActionType.MOVE_NORTH.index], 1e-6f)
    }

    @Test
    fun collectionObjectiveDoesNotInteractWithoutAVisibleReliableTarget() {
        val coordinator = ProgressionExplorationCoordinator()
        val line = RecognizedText(
            "Collect the crystal chunks",
            NormalizedBox(0.04f, 0.12f, 0.72f, 0.05f, "recognized_text", 0.96f),
            0.96f
        )
        coordinator.observe(listOf(line), 1_000L, null, null)
        val guidance = coordinator.observe(listOf(line), 2_200L, null, null)

        assertEquals(QuestObjectiveKind.COLLECT, guidance.activeObjective)
        assertEquals(0f, guidance.actionBias[ActionType.INTERACT.index], 1e-6f)
        assertTrue(guidance.actionBias[ActionType.MOVE_NORTH.index] > 0f)
    }

    @Test
    fun collectionObjectiveInteractsOnlyWhenReliableTargetIsCentered() {
        val coordinator = ProgressionExplorationCoordinator()
        val line = RecognizedText(
            "Collect the crystal chunks",
            NormalizedBox(0.04f, 0.12f, 0.72f, 0.05f, "recognized_text", 0.96f),
            0.96f
        )
        coordinator.observe(listOf(line), 1_000L, null, null)
        coordinator.observe(listOf(line), 2_200L, null, null)
        val frame = FrameBuffer(24, 16, IntArray(24 * 16))
        val scene = SceneAnalyzer().analyze(frame).copy(
            trackedEntities = listOf(
                EntityTrack(
                    id = 51L,
                    box = NormalizedBox(0.44f, 0.44f, 0.12f, 0.12f, "resource_candidate", 0.78f),
                    ageFrames = 3,
                    missedFrames = 0
                )
            )
        )

        val guidance = coordinator.observe(emptyList(), 0L, scene, null)
        assertEquals(0f, guidance.actionBias[ActionType.INTERACT.index], 1e-6f)
        assertTrue(guidance.actionBias[ActionType.MOVE_NORTH.index] > 0f)
    }

    @Test
    fun centeredLargeResourceTargetPrefersInteractionAfterApproach() {
        val coordinator = ProgressionExplorationCoordinator()
        val line = RecognizedText(
            "Collect the crystal chunks",
            NormalizedBox(0.04f, 0.12f, 0.72f, 0.05f, "recognized_text", 0.96f),
            0.96f
        )
        coordinator.observe(listOf(line), 1_000L, null, null)
        coordinator.observe(listOf(line), 2_200L, null, null)
        val frame = FrameBuffer(24, 16, IntArray(24 * 16))
        val scene = SceneAnalyzer().analyze(frame).copy(
            trackedEntities = listOf(
                EntityTrack(
                    id = 52L,
                    box = NormalizedBox(0.38f, 0.38f, 0.24f, 0.24f, "resource_candidate", 0.82f),
                    ageFrames = 4,
                    missedFrames = 0
                )
            )
        )

        val guidance = coordinator.observe(emptyList(), 0L, scene, null)
        assertTrue(guidance.actionBias[ActionType.INTERACT.index] > 0f)
    }

    @Test
    fun growingCenteredTargetStrengthensApproachPreference() {
        val coordinator = ProgressionExplorationCoordinator()
        val line = RecognizedText(
            "Collect the crystal chunks",
            NormalizedBox(0.04f, 0.12f, 0.72f, 0.05f, "recognized_text", 0.96f),
            0.96f
        )
        coordinator.observe(listOf(line), 1_000L, null, null)
        coordinator.observe(listOf(line), 2_200L, null, null)
        val frame = FrameBuffer(24, 16, IntArray(24 * 16))
        fun target(size: Float) = SceneAnalyzer().analyze(frame).copy(
            trackedEntities = listOf(
                EntityTrack(
                    id = 73L,
                    box = NormalizedBox(0.5f - size / 2f, 0.5f - size / 2f, size, size, "resource_candidate", 0.82f),
                    ageFrames = 5,
                    missedFrames = 0
                )
            )
        )
        coordinator.observe(emptyList(), 0L, target(0.10f), null)
        val baseline = coordinator.guidance().actionBias[ActionType.MOVE_NORTH.index]
        coordinator.observe(emptyList(), 0L, target(0.14f), null)
        val afterProgress = coordinator.guidance().actionBias[ActionType.MOVE_NORTH.index]
        assertTrue(afterProgress > baseline)
    }

    @Test
    fun resourceDisappearanceAfterUnalignedInteractionIsNotCreditedAsCollection() {
        val coordinator = ProgressionExplorationCoordinator()
        val objective = RecognizedText(
            "Collect the crystal chunks",
            NormalizedBox(0.04f, 0.12f, 0.72f, 0.05f, "recognized_text", 0.96f),
            0.96f
        )
        coordinator.observe(listOf(objective), 1_000L, null, null)
        coordinator.observe(listOf(objective), 2_200L, null, null)
        val frame = FrameBuffer(24, 16, IntArray(24 * 16))
        val offCenter = SceneAnalyzer().analyze(frame).copy(
            trackedEntities = listOf(
                EntityTrack(
                    id = 991L,
                    box = NormalizedBox(0.72f, 0.42f, 0.12f, 0.12f, "resource_candidate", 0.82f),
                    ageFrames = 4,
                    missedFrames = 0
                )
            )
        )
        coordinator.observe(emptyList(), 0L, offCenter, null)
        val disappeared = SceneAnalyzer().analyze(frame).copy(
            temporalEvents = listOf(
                SceneTemporalEvent(
                    trackId = 991L,
                    label = "resource_candidate",
                    transition = "disappeared",
                    box = NormalizedBox(0.72f, 0.42f, 0.12f, 0.12f, "resource_candidate", 0.82f),
                    confidence = 0.90f
                )
            )
        )
        coordinator.observe(
            emptyList(), 0L, disappeared, null,
            lastAction = ActionType.INTERACT,
            actionDispatched = true,
            outcomeMeasured = true,
            stateChanged = true
        )
        assertTrue(coordinator.drainNewWorldMarkers().none { it.contains("likely_collected") })
    }

    @Test
    fun losingTrackedTargetClearsApproachFeedback() {
        val coordinator = ProgressionExplorationCoordinator()
        val frame = FrameBuffer(24, 16, IntArray(24 * 16))
        val scene = SceneAnalyzer().analyze(frame).copy(
            trackedEntities = listOf(
                EntityTrack(
                    id = 74L,
                    box = NormalizedBox(0.44f, 0.44f, 0.12f, 0.12f, "chest_or_reward", 0.82f),
                    ageFrames = 5,
                    missedFrames = 0
                )
            )
        )
        coordinator.observe(emptyList(), 0L, scene, null)
        coordinator.observe(emptyList(), 0L, null, null)
        assertEquals(0f, coordinator.guidance().actionBias[ActionType.MOVE_NORTH.index], 1e-6f)
    }

    @Test
    fun followAndInvestigateObjectivesAreRecognizedFromEnglishHudText() {
        val follow = ProgressionExplorationCoordinator()
        val followLine = RecognizedText(
            "Follow the path to the marked location",
            NormalizedBox(0.04f, 0.12f, 0.72f, 0.05f, "recognized_text", 0.96f),
            0.96f
        )
        follow.observe(listOf(followLine), 1_000L, null, null)
        assertEquals(
            QuestObjectiveKind.NAVIGATE,
            follow.observe(listOf(followLine), 2_200L, null, null).activeObjective
        )

        val investigate = ProgressionExplorationCoordinator()
        val investigateLine = RecognizedText(
            "Investigate the strange device",
            NormalizedBox(0.04f, 0.12f, 0.72f, 0.05f, "recognized_text", 0.96f),
            0.96f
        )
        investigate.observe(listOf(investigateLine), 3_000L, null, null)
        assertEquals(
            QuestObjectiveKind.INVESTIGATE,
            investigate.observe(listOf(investigateLine), 4_200L, null, null).activeObjective
        )
    }

    @Test
    fun hudInterpreterPrioritizesEnglishObjectiveMeaningOverIncidentalInteractionWords() {
        assertEquals("quest_objective", HudTextInterpreter.classify("Investigate and interact with the device"))
        assertEquals("quest_objective", HudTextInterpreter.classify("Follow the path and defeat the enemies"))
        assertEquals("resource_objective", HudTextInterpreter.classify("Collect the crystal chunks"))
    }

    @Test
    fun mixedHudInstructionsKeepThePrimaryQuestObjective() {
        val navigate = ProgressionExplorationCoordinator()
        val route = RecognizedText(
            "Go to the statue and interact with it",
            NormalizedBox(0.04f, 0.12f, 0.72f, 0.05f, "recognized_text", 0.96f),
            0.96f
        )
        navigate.observe(listOf(route), 1_000L, null, null)
        assertEquals(
            QuestObjectiveKind.NAVIGATE,
            navigate.observe(listOf(route), 2_200L, null, null).activeObjective
        )

        val collect = ProgressionExplorationCoordinator()
        val supplies = RecognizedText(
            "Collect the supplies and open the nearby chest",
            NormalizedBox(0.04f, 0.12f, 0.72f, 0.05f, "recognized_text", 0.96f),
            0.96f
        )
        collect.observe(listOf(supplies), 3_000L, null, null)
        assertEquals(
            QuestObjectiveKind.COLLECT,
            collect.observe(listOf(supplies), 4_200L, null, null).activeObjective
        )
    }

    @Test
    fun movingBlueCandidateCanBecomeHostileHypothesisAfterRepeatedMotion() {
        val tracker = SceneEntityTracker()
        fun candidate(x: Float) = NormalizedBox(
            x, 0.30f, 0.10f, 0.12f, "blue_actor_candidate", 0.56f
        )

        tracker.updateWithEvents(listOf(candidate(0.20f)))
        tracker.updateWithEvents(listOf(candidate(0.25f)))
        val update = tracker.updateWithEvents(listOf(candidate(0.30f)))

        assertTrue(update.tracks.any { it.box.label == "moving_actor_candidate" })
        assertTrue(update.tracks.none { it.box.label == "enemy_candidate" })
    }
    @Test
    fun defeatObjectiveDoesNotAttackUntilReliableHostileTargetIsVisible() {
        val coordinator = ProgressionExplorationCoordinator()
        val line = RecognizedText(
            "Defeat the nearby enemies",
            NormalizedBox(0.04f, 0.12f, 0.42f, 0.05f, "recognized_text", 0.96f),
            0.96f
        )
        coordinator.observe(listOf(line), 1_000L, null, null)
        val noTarget = coordinator.observe(listOf(line), 2_200L, null, null)
        assertEquals(0f, noTarget.actionBias[ActionType.ATTACK_NORMAL.index], 1e-6f)
        assertEquals(0f, noTarget.actionBias[ActionType.ATTACK_SKILL.index], 1e-6f)

        val frame = FrameBuffer(24, 16, IntArray(24 * 16))
        val hostileScene = SceneAnalyzer().analyze(frame).copy(
            trackedEntities = listOf(
                EntityTrack(
                    id = 901L,
                    box = NormalizedBox(0.44f, 0.42f, 0.12f, 0.14f, "enemy_or_hazard", 0.60f),
                    ageFrames = 3,
                    missedFrames = 0
                )
            )
        )
        val withTarget = coordinator.observe(emptyList(), 3_400L, hostileScene, null)
        assertEquals(0f, withTarget.actionBias[ActionType.ATTACK_NORMAL.index], 1e-6f)
        assertEquals(0f, withTarget.actionBias[ActionType.ATTACK_SKILL.index], 1e-6f)
        assertTrue(withTarget.actionBias[ActionType.MOVE_NORTH.index] > 0f)
    }

    @Test
    fun movingBlueActorHypothesisDoesNotEnableCombatTargeting() {
        val coordinator = ProgressionExplorationCoordinator()
        val line = RecognizedText(
            "Defeat the nearby enemies",
            NormalizedBox(0.04f, 0.12f, 0.42f, 0.05f, "recognized_text", 0.96f),
            0.96f
        )
        coordinator.observe(listOf(line), 1_000L, null, null)
        coordinator.observe(listOf(line), 2_200L, null, null)
        val frame = FrameBuffer(24, 16, IntArray(24 * 16))
        val movingBlueScene = SceneAnalyzer().analyze(frame).copy(
            trackedEntities = listOf(
                EntityTrack(
                    id = 902L,
                    box = NormalizedBox(0.44f, 0.42f, 0.12f, 0.14f, "moving_actor_candidate", 0.52f),
                    ageFrames = 4,
                    missedFrames = 0,
                    motionEvidence = 5
                )
            )
        )
        val guidance = coordinator.observe(emptyList(), 3_400L, movingBlueScene, null)
        assertEquals(0f, guidance.actionBias[ActionType.ATTACK_NORMAL.index], 1e-6f)
        assertEquals(0f, guidance.actionBias[ActionType.ATTACK_SKILL.index], 1e-6f)
    }

    @Test
    fun collectionObjectivePrefersSpecificResourceEvidenceOverGenericSalientRegion() {
        val coordinator = ProgressionExplorationCoordinator()
        val line = RecognizedText(
            "Collect the local specialties",
            NormalizedBox(0.04f, 0.12f, 0.72f, 0.05f, "recognized_text", 0.96f),
            0.96f
        )
        coordinator.observe(listOf(line), 1_000L, null, null)
        coordinator.observe(listOf(line), 2_200L, null, null)

        val frame = FrameBuffer(24, 16, IntArray(24 * 16))
        val scene = SceneAnalyzer().analyze(frame).copy(
            trackedEntities = listOf(
                EntityTrack(
                    id = 111L,
                    box = NormalizedBox(0.47f, 0.46f, 0.08f, 0.08f, "salient_object", 0.61f),
                    ageFrames = 5,
                    missedFrames = 0
                ),
                EntityTrack(
                    id = 112L,
                    box = NormalizedBox(0.12f, 0.40f, 0.08f, 0.08f, "resource_candidate", 0.56f),
                    ageFrames = 3,
                    missedFrames = 0
                )
            )
        )

        coordinator.observe(emptyList(), 0L, scene, null)
        val guidance = coordinator.guidance()
        assertTrue(guidance.actionBias[ActionType.MOVE_WEST.index] > 0f)
        assertTrue(guidance.actionBias[ActionType.CAM_LEFT.index] > 0f)
    }

    @Test
    fun collectionObjectiveUsesCenteredResourceWhenSpecificCandidatesAreAvailable() {
        val coordinator = ProgressionExplorationCoordinator()
        val line = RecognizedText(
            "Gather the materials",
            NormalizedBox(0.04f, 0.12f, 0.72f, 0.05f, "recognized_text", 0.96f),
            0.96f
        )
        coordinator.observe(listOf(line), 1_000L, null, null)
        coordinator.observe(listOf(line), 2_200L, null, null)

        val frame = FrameBuffer(24, 16, IntArray(24 * 16))
        val scene = SceneAnalyzer().analyze(frame).copy(
            trackedEntities = listOf(
                EntityTrack(
                    id = 113L,
                    box = NormalizedBox(0.14f, 0.40f, 0.08f, 0.08f, "resource_candidate", 0.58f),
                    ageFrames = 3,
                    missedFrames = 0
                ),
                EntityTrack(
                    id = 114L,
                    box = NormalizedBox(0.45f, 0.45f, 0.10f, 0.10f, "collectible_candidate", 0.60f),
                    ageFrames = 4,
                    missedFrames = 0
                )
            )
        )

        coordinator.observe(emptyList(), 0L, scene, null)
        val guidance = coordinator.guidance()
        assertTrue(guidance.actionBias[ActionType.MOVE_NORTH.index] > 0f)
        assertEquals(0f, guidance.actionBias[ActionType.INTERACT.index], 1e-6f)
        assertEquals(0f, guidance.actionBias[ActionType.CAM_LEFT.index], 1e-6f)
        assertEquals(0f, guidance.actionBias[ActionType.CAM_RIGHT.index], 1e-6f)
    }

    @Test
    fun commonGenshinResourceNamesBecomeCollectionObjectives() {
        val phrases = listOf(
            "Collect local specialties",
            "Gather materials and resources",
            "Mine cor lapis and crystal chunks",
            "Harvest silk flowers and valberries",
            "Collect noctilucous jade and scarabs"
        )
        phrases.forEachIndexed { index, phrase ->
            val coordinator = ProgressionExplorationCoordinator()
            val line = RecognizedText(
                phrase,
                NormalizedBox(0.04f, 0.12f, 0.72f, 0.05f, "recognized_text", 0.96f),
                0.96f
            )
            coordinator.observe(listOf(line), 1_000L, null, null)
            val guidance = coordinator.observe(listOf(line), 2_200L, null, null)
            assertEquals("Phrase: $phrase", QuestObjectiveKind.COLLECT, guidance.activeObjective)
            assertEquals("resource_objective", line.semanticTag)
        }
    }

    @Test
    fun restoredWorldMemoryRedirectsExplorationAfterRepeatedlySeeingKnownScene() {
        val original = ProgressionExplorationCoordinator()
        original.observe(emptyList(), 0L, null, 4242L)
        val persistedWorldHistory = original.drainNewWorldMarkers()
        assertTrue(persistedWorldHistory.any { it == "amgai:world:scene:4242" })

        val restored = ProgressionExplorationCoordinator()
        restored.restore(emptyList(), persistedWorldHistory)

        val first = restored.observe(emptyList(), 0L, null, 4242L)
        val second = restored.observe(emptyList(), 0L, null, 4242L)
        val repeated = restored.observe(emptyList(), 0L, null, 4242L)

        assertTrue(first.actionBias[ActionType.EXPLORE_BURST.index] >
            repeated.actionBias[ActionType.EXPLORE_BURST.index])
        assertTrue(second.actionBias[ActionType.EXPLORE_BURST.index] >=
            repeated.actionBias[ActionType.EXPLORE_BURST.index])
        assertTrue(repeated.actionBias[ActionType.MOVE_WEST.index] > 0f)
        assertTrue(repeated.actionBias[ActionType.CAM_LEFT.index] > 0f)
    }

    @Test
    fun discoveringDifferentSceneResetsRepeatedViewExplorationNudge() {
        val coordinator = ProgressionExplorationCoordinator()
        repeat(4) { coordinator.observe(emptyList(), 0L, null, 4242L) }
        val revisiting = coordinator.guidance()
        assertTrue(revisiting.actionBias[ActionType.MOVE_WEST.index] > 0f)

        val newScene = coordinator.observe(emptyList(), 0L, null, 4243L)
        assertEquals(0f, newScene.actionBias[ActionType.MOVE_WEST.index], 1e-6f)
        assertEquals(0.14f, newScene.actionBias[ActionType.EXPLORE_BURST.index], 1e-6f)
    }

    @Test
    fun discoveredResourceIsPersistedAndRestoredAsKnownNotCollected() {
        val frame = FrameBuffer(24, 16, IntArray(24 * 16))
        val resource = EntityTrack(
            id = 710L,
            box = NormalizedBox(0.44f, 0.44f, 0.12f, 0.12f, "resource_candidate", 0.78f),
            ageFrames = 3,
            missedFrames = 0
        )
        val original = ProgressionExplorationCoordinator()
        original.observe(emptyList(), 0L, SceneAnalyzer().analyze(frame).copy(trackedEntities = listOf(resource)), 991L)
        val markers = original.drainNewWorldMarkers()
        assertTrue(markers.any { it.contains(":resource:seen:991:resource_candidate:") })
        assertTrue(markers.none { it.contains(":resource:likely_collected:") })

        val restored = ProgressionExplorationCoordinator()
        restored.restore(emptyList(), markers)
        restored.observe(emptyList(), 0L, SceneAnalyzer().analyze(frame).copy(trackedEntities = listOf(resource)), 991L)
        assertTrue(restored.drainNewWorldMarkers().isEmpty())
    }

    @Test
    fun resourceDiscoveryIsRememberedDuringFreeExplorationWithoutCollectObjective() {
        val frame = FrameBuffer(24, 16, IntArray(24 * 16))
        val resource = EntityTrack(
            id = 709L,
            box = NormalizedBox(0.44f, 0.44f, 0.12f, 0.12f, "resource_candidate", 0.78f),
            ageFrames = 3,
            missedFrames = 0
        )
        val coordinator = ProgressionExplorationCoordinator()
        val guidance = coordinator.observe(
            emptyList(), 0L,
            SceneAnalyzer().analyze(frame).copy(trackedEntities = listOf(resource)),
            990L
        )

        assertNull(guidance.activeObjective)
        val markers = coordinator.drainNewWorldMarkers()
        assertTrue(markers.any { it.contains(":resource:seen:990:resource_candidate:") })
        assertTrue(markers.none { it.contains(":resource:likely_collected:") })
    }

    @Test
    fun resourceDisappearanceAfterMeasuredInteractionIsRememberedAsLikelyCollected() {
        val frame = FrameBuffer(24, 16, IntArray(24 * 16))
        val resource = EntityTrack(
            id = 711L,
            box = NormalizedBox(0.44f, 0.44f, 0.12f, 0.12f, "resource_candidate", 0.78f),
            ageFrames = 3,
            missedFrames = 0
        )
        val coordinator = ProgressionExplorationCoordinator()
        coordinator.observe(emptyList(), 0L, SceneAnalyzer().analyze(frame).copy(trackedEntities = listOf(resource)), 992L)
        coordinator.drainNewWorldMarkers()

        coordinator.observe(
            emptyList(), 0L,
            SceneAnalyzer().analyze(frame).copy(
                temporalEvents = listOf(
                    SceneTemporalEvent(711L, "resource_candidate", "disappeared", resource.box, 0.78f)
                )
            ),
            992L,
            lastAction = ActionType.INTERACT,
            actionDispatched = true,
            outcomeMeasured = true
        )
        val markers = coordinator.drainNewWorldMarkers()
        assertTrue(markers.any { it.contains(":resource:likely_collected:992:resource_candidate:") })
    }

    @Test
    fun resourceDisappearanceDuringCameraPanIsNotCreditedAsCollection() {
        val frame = FrameBuffer(24, 16, IntArray(24 * 16))
        val resource = EntityTrack(
            id = 714L,
            box = NormalizedBox(0.44f, 0.44f, 0.12f, 0.12f, "resource_candidate", 0.78f),
            ageFrames = 3,
            missedFrames = 0
        )
        val coordinator = ProgressionExplorationCoordinator()
        coordinator.observe(emptyList(), 0L, SceneAnalyzer().analyze(frame).copy(trackedEntities = listOf(resource)), 993L)
        coordinator.drainNewWorldMarkers()
        coordinator.observe(emptyList(), 0L, SceneAnalyzer().analyze(frame).copy(
            motionEnergy = 0.10f,
            temporalEvents = listOf(
                SceneTemporalEvent(714L, "resource_candidate", "disappeared", resource.box, 0.90f)
            )
        ), 993L, lastAction = ActionType.INTERACT, actionDispatched = true, outcomeMeasured = true)
        assertTrue(coordinator.drainNewWorldMarkers().none { it.contains(":resource:likely_collected:") })
    }

    @Test
    fun resourceDisappearanceDuringMultiObjectOcclusionIsNotCreditedAsCollection() {
        val frame = FrameBuffer(24, 16, IntArray(24 * 16))
        val resource = EntityTrack(
            id = 713L,
            box = NormalizedBox(0.44f, 0.44f, 0.12f, 0.12f, "resource_candidate", 0.78f),
            ageFrames = 3,
            missedFrames = 0
        )
        val coordinator = ProgressionExplorationCoordinator()
        coordinator.observe(
            emptyList(), 0L,
            SceneAnalyzer().analyze(frame).copy(trackedEntities = listOf(resource)),
            994L
        )
        coordinator.drainNewWorldMarkers()
        coordinator.observe(
            emptyList(), 0L,
            SceneAnalyzer().analyze(frame).copy(
                temporalEvents = listOf(
                    SceneTemporalEvent(713L, "resource_candidate", "disappeared", resource.box, 0.78f),
                    SceneTemporalEvent(
                        714L, "salient_object", "disappeared",
                        NormalizedBox(0.18f, 0.30f, 0.10f, 0.10f, "salient_object", 0.80f),
                        0.80f
                    )
                )
            ),
            994L,
            lastAction = ActionType.INTERACT,
            actionDispatched = true,
            outcomeMeasured = true
        )

        assertTrue(coordinator.drainNewWorldMarkers().none {
            it.contains(":resource:likely_collected:")
        })
    }

    @Test
    fun resourceDisappearanceWithoutMeasuredInteractionIsNotMarkedCollected() {
        val frame = FrameBuffer(24, 16, IntArray(24 * 16))
        val resource = EntityTrack(
            id = 712L,
            box = NormalizedBox(0.44f, 0.44f, 0.12f, 0.12f, "resource_candidate", 0.78f),
            ageFrames = 3,
            missedFrames = 0
        )
        val coordinator = ProgressionExplorationCoordinator()
        coordinator.observe(emptyList(), 0L, SceneAnalyzer().analyze(frame).copy(trackedEntities = listOf(resource)), 993L)
        coordinator.drainNewWorldMarkers()
        coordinator.observe(
            emptyList(), 0L,
            SceneAnalyzer().analyze(frame).copy(
                temporalEvents = listOf(
                    SceneTemporalEvent(712L, "resource_candidate", "disappeared", resource.box, 0.78f)
                )
            ),
            993L
        )
        assertTrue(coordinator.drainNewWorldMarkers().none { it.contains(":resource:likely_collected:") })
    }

    @Test
    fun repeatedMeasuredTwoStepRouteIsPersistedForLaterExploration() {
        val coordinator = ProgressionExplorationCoordinator()
        coordinator.observe(emptyList(), 0L, null, 620L)
        coordinator.observe(
            emptyList(), 0L, null, 621L,
            lastAction = ActionType.MOVE_EAST,
            actionDispatched = true,
            outcomeMeasured = true,
            stateChanged = true,
            routeOutcome = 0.8f
        )
        coordinator.observe(
            emptyList(), 0L, null, 622L,
            lastAction = ActionType.MOVE_NORTH,
            actionDispatched = true,
            outcomeMeasured = true,
            stateChanged = true,
            routeOutcome = 0.8f
        )
        // Repeat the same measured two-step route to establish corroboration.
        coordinator.observe(emptyList(), 0L, null, 620L)
        coordinator.observe(
            emptyList(), 0L, null, 621L,
            lastAction = ActionType.MOVE_EAST,
            actionDispatched = true,
            outcomeMeasured = true,
            stateChanged = true,
            routeOutcome = 0.8f
        )
        coordinator.observe(
            emptyList(), 0L, null, 622L,
            lastAction = ActionType.MOVE_NORTH,
            actionDispatched = true,
            outcomeMeasured = true,
            stateChanged = true,
            routeOutcome = 0.8f
        )
        val markers = coordinator.drainNewWorldMarkers()
        assertTrue(markers.any { it.startsWith("amgai:world:path_sequence:620:") && it.endsWith(":2:v1") })

        val restored = ProgressionExplorationCoordinator()
        restored.restore(emptyList(), markers)
        restored.observe(emptyList(), 0L, null, 620L)
        assertTrue(restored.guidance().actionBias[ActionType.MOVE_EAST.index] > 0f)

        // Once the first measured edge reaches the stored middle scene, the
        // sequence memory can also suggest its learned continuation.
        val continuation = restored.observe(
            emptyList(), 0L, null, 621L,
            lastAction = ActionType.MOVE_EAST,
            actionDispatched = true,
            outcomeMeasured = true,
            stateChanged = true,
            routeOutcome = 0.8f
        )
        assertTrue(continuation.actionBias[ActionType.MOVE_NORTH.index] > 0f)
    }

    @Test
    fun routeSequenceEvidenceCounterSaturatesInsteadOfOverflowing() {
        val coordinator = ProgressionExplorationCoordinator()
        val restoredSequence = "amgai:world:path_sequence:620:" +
            "${ActionType.MOVE_EAST.index}:621:${ActionType.MOVE_NORTH.index}:622:8000:${Int.MAX_VALUE}:v1"
        coordinator.restore(emptyList(), listOf(restoredSequence))

        coordinator.observe(emptyList(), 0L, null, 620L)
        coordinator.observe(
            emptyList(), 0L, null, 621L,
            lastAction = ActionType.MOVE_EAST,
            actionDispatched = true,
            outcomeMeasured = true,
            stateChanged = true,
            routeOutcome = 0.8f
        )
        coordinator.observe(
            emptyList(), 0L, null, 622L,
            lastAction = ActionType.MOVE_NORTH,
            actionDispatched = true,
            outcomeMeasured = true,
            stateChanged = true,
            routeOutcome = 0.8f
        )

        assertTrue(
            coordinator.drainNewWorldMarkers().any {
                it.startsWith("amgai:world:path_sequence:620:") &&
                    it.endsWith(":${Int.MAX_VALUE}:v1")
            }
        )
    }

    @Test
    fun unmeasuredGapBreaksTwoStepRouteSequence() {
        val coordinator = ProgressionExplorationCoordinator()
        coordinator.observe(emptyList(), 0L, null, 630L)
        coordinator.observe(
            emptyList(), 0L, null, 631L,
            lastAction = ActionType.MOVE_EAST,
            actionDispatched = true,
            outcomeMeasured = true,
            stateChanged = true,
            routeOutcome = 0.8f
        )
        coordinator.observe(emptyList(), 0L, null, 632L)
        val markers = coordinator.drainNewWorldMarkers()
        assertTrue(markers.none { it.startsWith("amgai:world:path_sequence:") })
    }

    @Test
    fun routeEvidenceForDifferentDestinationsDoesNotLeakAcrossBranches() {
        val coordinator = ProgressionExplorationCoordinator()
        coordinator.observe(emptyList(), 0L, null, 610L)
        coordinator.observe(
            emptyList(), 0L, null, 611L,
            lastAction = ActionType.MOVE_EAST,
            actionDispatched = true,
            outcomeMeasured = true,
            stateChanged = true,
            routeOutcome = 0.9f
        )
        coordinator.observe(emptyList(), 0L, null, 610L)
        coordinator.observe(
            emptyList(), 0L, null, 612L,
            lastAction = ActionType.MOVE_EAST,
            actionDispatched = true,
            outcomeMeasured = true,
            stateChanged = false,
            routeOutcome = -0.9f
        )

        val restored = ProgressionExplorationCoordinator()
        restored.restore(emptyList(), coordinator.drainNewWorldMarkers())
        restored.observe(emptyList(), 0L, null, 610L)
        val guidance = restored.guidance()
        assertTrue(guidance.actionBias[ActionType.MOVE_EAST.index] > 0f)
    }

    @Test
    fun measuredTransitionIsPersistedAndRestoredAsSoftRoutePreference() {
        val original = ProgressionExplorationCoordinator()
        original.observe(emptyList(), 0L, null, 200L)
        original.observe(
            emptyList(), 0L, null, 201L,
            lastAction = ActionType.MOVE_EAST,
            actionDispatched = true,
            outcomeMeasured = true,
            stateChanged = true,
            routeOutcome = 0.65f
        )
        val markers = original.drainNewWorldMarkers()
        assertTrue(markers.any { it.startsWith("amgai:world:path_edge:200:") })

        val restored = ProgressionExplorationCoordinator()
        restored.restore(emptyList(), markers)
        assertEquals(0f, restored.guidance().actionBias[ActionType.MOVE_EAST.index], 0.0001f)
        restored.observe(emptyList(), 0L, null, 200L)
        assertTrue(restored.guidance().actionBias[ActionType.MOVE_EAST.index] > 0f)
        assertTrue(restored.guidance().actionBias[ActionType.MOVE_WEST.index] == 0f)
    }

    @Test
    fun routeMemoryPrefersMeasuredPositiveTransitionWithoutBlockingOtherActions() {
        val coordinator = ProgressionExplorationCoordinator()
        coordinator.observe(emptyList(), 0L, null, 300L)
        coordinator.observe(
            emptyList(), 0L, null, 301L,
            lastAction = ActionType.MOVE_NORTH,
            actionDispatched = true,
            outcomeMeasured = true,
            stateChanged = true,
            routeOutcome = 0.8f
        )
        coordinator.observe(emptyList(), 0L, null, 300L)
        val guidance = coordinator.guidance()
        assertTrue(guidance.actionBias[ActionType.MOVE_NORTH.index] > 0f)
        assertTrue(guidance.actionBias[ActionType.MOVE_EAST.index] == 0f)
        assertTrue(guidance.actionBias[ActionType.ATTACK_NORMAL.index] == 0f)
    }

    @Test
    fun measuredActionWithoutSceneChangeStillUpdatesRouteMemory() {
        val coordinator = ProgressionExplorationCoordinator()
        coordinator.observe(emptyList(), 0L, null, 505L)
        coordinator.observe(
            emptyList(), 0L, null, 505L,
            lastAction = ActionType.MOVE_EAST,
            actionDispatched = true,
            outcomeMeasured = true,
            stateChanged = false,
            routeOutcome = -0.75f
        )
        val guidance = coordinator.guidance()
        assertTrue(guidance.actionBias[ActionType.MOVE_EAST.index] < 0f)
        assertTrue(guidance.actionBias[ActionType.MOVE_EAST.index] > -0.08f)
        assertEquals(0f, guidance.actionBias[ActionType.MOVE_WEST.index], 1e-6f)
    }

    @Test
    fun measuredUnproductiveRouteReceivesSoftPenaltyNotActionMask() {
        val coordinator = ProgressionExplorationCoordinator()
        coordinator.observe(emptyList(), 0L, null, 400L)
        coordinator.observe(
            emptyList(), 0L, null, 401L,
            lastAction = ActionType.MOVE_WEST,
            actionDispatched = true,
            outcomeMeasured = true,
            stateChanged = false,
            routeOutcome = -0.8f
        )
        coordinator.observe(emptyList(), 0L, null, 400L)
        val guidance = coordinator.guidance()
        assertTrue(guidance.actionBias[ActionType.MOVE_WEST.index] < 0f)
        assertTrue(guidance.actionBias[ActionType.MOVE_EAST.index] == 0f)
        assertTrue(guidance.actionBias[ActionType.MOVE_WEST.index] > -0.08f)
    }

    @Test
    fun questProgressParserReadsSlashAndOfCounters() {
        assertEquals(QuestProgressSnapshot(2, 5), QuestProgressParser.parse("Collect items 2/5"))
        assertEquals(QuestProgressSnapshot(3, 7), QuestProgressParser.parse("Collect items 3 of 7"))
    }

    @Test
    fun questProgressParserNormalizesArabicIndicDigitsAndRejectsInvalidCounters() {
        assertEquals(QuestProgressSnapshot(2, 5), QuestProgressParser.parse("اجمع العناصر ٢/٥"))
        assertEquals(QuestProgressSnapshot(4, 8), QuestProgressParser.parse("اجمع العناصر ۴/۸"))
        assertNull(QuestProgressParser.parse("Collect items 6/5"))
        assertNull(QuestProgressParser.parse("Adventure Rank 35"))
        assertNull(QuestProgressParser.parse("Collect items 1/0"))
    }

    @Test
    fun questProgressTrackerRequiresRepeatedFramesAndSurvivesBriefOcrDropout() {
        val tracker = QuestProgressTracker()
        val box = NormalizedBox(0f, 0f, 1f, 1f, "quest_text", 0.95f)
        val first = listOf(RecognizedText("Collect 2/5", box, 0.95f))
        val updated = listOf(RecognizedText("Collect 3/5", box, 0.95f))

        assertNull(tracker.observe(first))
        assertEquals(QuestProgressSnapshot(2, 5), tracker.observe(first))
        assertEquals(QuestProgressSnapshot(2, 5), tracker.observe(emptyList()))
        assertEquals(QuestProgressSnapshot(2, 5), tracker.observe(updated))
        assertEquals(QuestProgressSnapshot(3, 5), tracker.observe(updated))
    }

    @Test
    fun coordinatorExposesStableObjectiveProgressToGameplayGuidance() {
        val coordinator = ProgressionExplorationCoordinator()
        val box = NormalizedBox(0f, 0f, 1f, 1f, "quest_text", 0.95f)
        val frame = listOf(RecognizedText("Collect 3 apples 1/3", box, 0.95f))

        coordinator.observe(frame, 100L, null, null)
        coordinator.observe(frame, 200L, null, null)
        assertNull(coordinator.guidance().objectiveProgress)
        coordinator.observe(frame, 300L, null, null)

        assertEquals(QuestObjectiveKind.COLLECT, coordinator.guidance().activeObjective)
        assertEquals(QuestProgressSnapshot(1, 3), coordinator.guidance().objectiveProgress)
    }

}
