package com.amgai.aicore

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.CRC32

/**
 * Binary checkpoint serializer for AMGAI custom neural network weights & optimizer state.
 * Format:
 *  - Magic bytes: "AIMA" (4 bytes)
 *  - Format version: Int (2; reads v1/v2 and expands legacy action heads)
 *  - Payload length: Int
 *  - Payload CRC32: Long
 *  - Payload: config + training metadata + every Parameter (name, size, data, m, v)
 */
object CheckpointIO {
    private val MAGIC = byteArrayOf('A'.code.toByte(), 'I'.code.toByte(), 'M'.code.toByte(), 'A'.code.toByte())
    private const val FORMAT_VERSION = 2

    data class CheckpointSummary(
        val version: String,
        val generationTag: String,
        val parameterCount: Int,
        val totalTrainSteps: Long,
        val optimizerStep: Long,
        val cumulativeWeightDelta: Double,
        val lastLoss: Double,
        val bytesWritten: Long,
        val crc32Hex: String
    )

    fun save(network: AmgaiNetwork, file: File): CheckpointSummary {
        file.parentFile?.mkdirs()
        val payloadBaos = ByteArrayOutputStream()
        DataOutputStream(payloadBaos).use { out ->
            val cfg = network.config
            out.writeUTF(cfg.version)
            out.writeInt(cfg.gridH)
            out.writeInt(cfg.gridW)
            out.writeInt(cfg.gridChannels)
            out.writeInt(cfg.convOutChannels)
            out.writeInt(cfg.telemetryDim)
            out.writeInt(cfg.latentDim)
            out.writeInt(cfg.hiddenDim)
            out.writeInt(cfg.actionCount)
            out.writeInt(cfg.continuousActionDim)

            out.writeUTF(network.generationTag)
            out.writeLong(network.totalTrainSteps)
            out.writeLong(network.totalEnvironmentSteps)
            out.writeDouble(network.cumulativeWeightDelta)
            out.writeDouble(network.lastLoss)
            out.writeFloat(network.optimizer.learningRate)
            out.writeFloat(network.optimizer.weightDecay)
            out.writeFloat(network.optimizer.maxGradNorm)
            out.writeLong(network.optimizer.stepCount)

            val params = network.allParameters()
            out.writeInt(params.size)
            for (p in params) {
                out.writeUTF(p.name)
                out.writeInt(p.size)
                for (i in 0 until p.size) out.writeFloat(p.data[i])
                for (i in 0 until p.size) out.writeFloat(p.m[i])
                for (i in 0 until p.size) out.writeFloat(p.v[i])
            }
            out.flush()
        }

        val payload = payloadBaos.toByteArray()
        val crc = CRC32().apply { update(payload) }.value

        // Write and fsync a unique temporary file before replacing the last known-good checkpoint.
        val parentDir = file.absoluteFile.parentFile
            ?: throw IllegalStateException("Checkpoint must have a parent directory")
        check(parentDir.exists() || parentDir.mkdirs()) { "Cannot create checkpoint directory: $parentDir" }
        val tmp = Files.createTempFile(parentDir.toPath(), "${file.name}.", ".tmp")
        // Preserve the last known-good checkpoint before replacing it. Never rotate a
        // corrupt primary over a valid backup.
        val backup = backupFile(file)
        if (file.exists() && runCatching { load(file) }.isSuccess) {
            val backupTmp = Files.createTempFile(parentDir.toPath(), "${file.name}.backup.", ".tmp")
            try {
                FileInputStream(file).use { input ->
                    FileOutputStream(backupTmp.toFile()).use { output ->
                        input.copyTo(output)
                        output.fd.sync()
                    }
                }
                try {
                    Files.move(backupTmp, backup.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(backupTmp, backup.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                Files.deleteIfExists(backupTmp)
            }
        }

        try {
            FileOutputStream(tmp.toFile()).use { fos ->
                val buffered = BufferedOutputStream(fos)
                val out = DataOutputStream(buffered)
                out.write(MAGIC)
                out.writeInt(FORMAT_VERSION)
                out.writeInt(payload.size)
                out.writeLong(crc)
                out.write(payload)
                out.flush()
                fos.fd.sync()
            }
            try {
                Files.move(tmp, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            // Persist the directory entry where supported, after the checkpoint replacement.
            runCatching {
                java.nio.channels.FileChannel.open(
                    parentDir.toPath(),
                    java.nio.file.StandardOpenOption.READ
                ).use { channel -> channel.force(true) }
            }
        } finally {
            Files.deleteIfExists(tmp)
        }

        return CheckpointSummary(
            version = network.config.version,
            generationTag = network.generationTag,
            parameterCount = network.parameterCount(),
            totalTrainSteps = network.totalTrainSteps,
            optimizerStep = network.optimizer.stepCount,
            cumulativeWeightDelta = network.cumulativeWeightDelta,
            lastLoss = network.lastLoss,
            bytesWritten = file.length(),
            crc32Hex = crc.toString(16).padStart(8, '0')
        )
    }

    fun load(file: File): AmgaiNetwork {
        require(file.exists() && file.length() > 20L) { "Checkpoint file missing or corrupted: ${file.absolutePath}" }
        return BufferedInputStream(FileInputStream(file)).use { load(it) }
    }

    /** Loads the active checkpoint, falling back to its last validated backup if needed. */
    fun loadWithBackup(file: File): AmgaiNetwork {
        val primaryAttempt = runCatching { load(file) }
        if (primaryAttempt.isSuccess) return primaryAttempt.getOrThrow()
        val primaryFailure = primaryAttempt.exceptionOrNull()
            ?: IllegalStateException("Primary checkpoint could not be loaded")
        val backup = backupFile(file)
        try {
            return load(backup)
        } catch (backupFailure: Exception) {
            primaryFailure.addSuppressed(backupFailure)
            throw primaryFailure
        }
    }

    private fun backupFile(file: File): File = File(file.parentFile, "${file.name}.bak")

    fun load(inputStream: InputStream): AmgaiNetwork {
        val din = DataInputStream(inputStream)
        val magic = ByteArray(4)
        din.readFully(magic)
        require(magic.contentEquals(MAGIC)) { "Invalid AMGAI checkpoint magic header" }
        val fmtVersion = din.readInt()
        require(fmtVersion in 1..FORMAT_VERSION) { "Unsupported checkpoint format version: $fmtVersion" }
        val payloadLen = din.readInt()
        require(payloadLen in 32..64 * 1024 * 1024) { "Invalid checkpoint payload length: $payloadLen" }
        val expectedCrc = din.readLong()
        val payload = ByteArray(payloadLen)
        din.readFully(payload)
        require(din.read() == -1) { "Checkpoint contains unexpected data after its payload." }
        val actualCrc = CRC32().apply { update(payload) }.value
        require(actualCrc == expectedCrc) {
            "Checkpoint CRC32 mismatch: expected=${expectedCrc.toString(16)}, actual=${actualCrc.toString(16)}"
        }

        DataInputStream(payload.inputStream()).use { inp ->
            val version = inp.readUTF()
            val config = AmgaiConfig(
                gridH = inp.readInt(),
                gridW = inp.readInt(),
                gridChannels = inp.readInt(),
                convOutChannels = inp.readInt(),
                telemetryDim = inp.readInt(),
                latentDim = inp.readInt(),
                hiddenDim = inp.readInt(),
                actionCount = inp.readInt(),
                continuousActionDim = inp.readInt(),
                version = version
            )
            val net = AmgaiNetwork(config = config, seed = 0L)
            net.generationTag = inp.readUTF()
            net.totalTrainSteps = inp.readLong()
            net.totalEnvironmentSteps = inp.readLong()
            val cumDelta = inp.readDouble()
            val lastLoss = inp.readDouble()
            val lr = inp.readFloat()
            val wd = inp.readFloat()
            // Version 1 checkpoints predate persisted gradient clipping configuration.
            val maxGradNorm = if (fmtVersion >= 2) inp.readFloat() else net.optimizer.maxGradNorm
            val optSteps = inp.readLong()
            require(cumDelta.isFinite() && cumDelta >= 0.0 && lastLoss.isFinite() &&
                lr.isFinite() && lr > 0f && wd.isFinite() && wd >= 0f &&
                maxGradNorm.isFinite() && maxGradNorm >= 0f &&
                net.totalTrainSteps >= 0L && net.totalEnvironmentSteps >= 0L && optSteps >= 0L
            ) {
                "Checkpoint metadata contains invalid numeric values"
            }
            net.cumulativeWeightDelta = cumDelta
            net.lastLoss = lastLoss
            net.optimizer.learningRate = lr
            net.optimizer.weightDecay = wd
            net.optimizer.maxGradNorm = maxGradNorm
            net.optimizer.stepCount = optSteps

            val paramCount = inp.readInt()
            val byName = net.allParameters().associateBy { it.name }
            require(paramCount == byName.size) { "Parameter tensor count mismatch: $paramCount != ${byName.size}" }

            val loadedNames = HashSet<String>(paramCount)
            repeat(paramCount) {
                val name = inp.readUTF()
                require(loadedNames.add(name)) { "Duplicate parameter in checkpoint: $name" }
                val size = inp.readInt()
                val p = byName[name] ?: throw IllegalArgumentException("Unknown parameter in checkpoint: $name")
                require(p.size == size) { "Parameter size mismatch for $name: $size != ${p.size}" }
                for (i in 0 until size) {
                    val w = inp.readFloat()
                    require(w.isFinite()) { "Checkpoint contains non-finite weight in $name[$i]" }
                    p.data[i] = w
                }
                for (i in 0 until size) {
                    val m = inp.readFloat()
                    require(m.isFinite()) { "Checkpoint contains non-finite Adam m in $name[$i]" }
                    p.m[i] = m
                }
                for (i in 0 until size) {
                    val v = inp.readFloat()
                    require(v.isFinite() && v >= 0f) { "Checkpoint contains invalid Adam v in $name[$i]" }
                    p.v[i] = v
                }
            }
            require(loadedNames.size == byName.size && loadedNames.containsAll(byName.keys)) {
                "Checkpoint is missing one or more model parameters."
            }
            require(inp.available() == 0) { "Checkpoint payload contains unexpected trailing data." }
            return expandLegacyActionSpace(net)
        }
    }

    /**
     * Expands legacy policies without discarding learned parameters.
     * Existing action indices remain stable; new actor rows start from the new model's
     * initializer, while curiosity input columns for new actions start at zero.
     */
    private fun expandLegacyActionSpace(legacy: AmgaiNetwork): AmgaiNetwork {
        if (legacy.config.actionCount == ActionType.COUNT) return legacy
        require(legacy.config.actionCount in 1 until ActionType.COUNT) {
            "Unsupported legacy action count: ${legacy.config.actionCount}"
        }
        val expandedConfig = legacy.config.copy(
            actionCount = ActionType.COUNT,
            version = "${legacy.config.version}-actions${ActionType.COUNT}"
        )
        val expanded = AmgaiNetwork(expandedConfig, seed = 0L)
        val oldParams = legacy.allParameters().associateBy { it.name }
        val newParams = expanded.allParameters().associateBy { it.name }

        for ((name, target) in newParams) {
            val source = oldParams[name] ?: error("Legacy checkpoint is missing parameter $name")
            when {
                source.size == target.size -> target.copyFrom(source)
                name == "actor.discrete.w" -> {
                    val oldRows = legacy.config.actionCount
                    val rowWidth = legacy.config.hiddenDim
                    require(source.size == oldRows * rowWidth && target.size == ActionType.COUNT * rowWidth)
                    for (row in 0 until oldRows) {
                        val offset = row * rowWidth
                        source.data.copyInto(target.data, offset, offset, offset + rowWidth)
                        source.m.copyInto(target.m, offset, offset, offset + rowWidth)
                        source.v.copyInto(target.v, offset, offset, offset + rowWidth)
                    }
                }
                name == "actor.discrete.b" -> {
                    source.data.copyInto(target.data, 0, 0, source.size)
                    source.m.copyInto(target.m, 0, 0, source.size)
                    source.v.copyInto(target.v, 0, 0, source.size)
                }
                name == "curiosity.fc1.w" -> {
                    val oldInput = legacy.config.latentDim + legacy.config.actionCount
                    val newInput = expandedConfig.latentDim + expandedConfig.actionCount
                    require(source.size == legacy.config.latentDim * oldInput)
                    require(target.size == expandedConfig.latentDim * newInput)
                    for (row in 0 until expandedConfig.latentDim) {
                        val oldOffset = row * oldInput
                        val newOffset = row * newInput
                        // Latent columns and all legacy action columns keep their exact positions.
                        source.data.copyInto(target.data, newOffset, oldOffset, oldOffset + oldInput)
                        source.m.copyInto(target.m, newOffset, oldOffset, oldOffset + oldInput)
                        source.v.copyInto(target.v, newOffset, oldOffset, oldOffset + oldInput)
                        // Newly introduced action features start neutral, including Adam moments.
                        for (column in oldInput until newInput) {
                            target.data[newOffset + column] = 0f
                            target.m[newOffset + column] = 0f
                            target.v[newOffset + column] = 0f
                        }
                    }
                }
                else -> error("Unexpected legacy parameter shape for $name: ${source.size} -> ${target.size}")
            }
        }
        expanded.generationTag = legacy.generationTag
        expanded.totalTrainSteps = legacy.totalTrainSteps
        expanded.totalEnvironmentSteps = legacy.totalEnvironmentSteps
        expanded.cumulativeWeightDelta = legacy.cumulativeWeightDelta
        expanded.lastLoss = legacy.lastLoss
        expanded.optimizer.learningRate = legacy.optimizer.learningRate
        expanded.optimizer.weightDecay = legacy.optimizer.weightDecay
        expanded.optimizer.maxGradNorm = legacy.optimizer.maxGradNorm
        expanded.optimizer.stepCount = legacy.optimizer.stepCount
        return expanded
    }

    fun inspect(file: File): CheckpointSummary {
        val net = load(file)
        val crc = file.inputStream().use { ins ->
            val din = DataInputStream(ins)
            val header = ByteArray(12) // magic + version + length
            din.readFully(header)
            din.readLong().toString(16).padStart(8, '0')
        }
        return CheckpointSummary(
            version = net.config.version,
            generationTag = net.generationTag,
            parameterCount = net.parameterCount(),
            totalTrainSteps = net.totalTrainSteps,
            optimizerStep = net.optimizer.stepCount,
            cumulativeWeightDelta = net.cumulativeWeightDelta,
            lastLoss = net.lastLoss,
            bytesWritten = file.length(),
            crc32Hex = crc
        )
    }
}
