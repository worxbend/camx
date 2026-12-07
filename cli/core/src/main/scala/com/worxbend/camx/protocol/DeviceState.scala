package com.worxbend.camx.protocol

/** One camera state. `accepted` is not decided here: a reply also needs HTTP 200. */
final case class DeviceState(
    firmware: String,
    api: Int,
    apiMinor: Int,
    result: ResultCode,
    epoch: Epoch,
    seq: Seq,
    isArmed: Boolean,
    isReferenced: Boolean,
    isStopped: Boolean,
    isMoving: Boolean,
    isJogging: Boolean,
    isQueued: Boolean,
    fault: FaultCode,
    isCommissioned: Boolean,
    isStorageOk: Boolean,
    isSettingsDirty: Boolean,
    etaSeconds: Double,
    motion: MotionScales,
    axes: Axes,
    maxTickGapMicros: Long,
    maxTickCostMicros: Long,
    timingFaults: Long,
    lastPose: Pose,
    presets: Presets,
) derives CanEqual
