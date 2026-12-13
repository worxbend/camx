package dev.camx.remote.protocol

/** Typed representation of firmware `result` and `fault` status strings from API v1. */
sealed interface FirmwareCode {
    val wireValue: String

    data object Ok : FirmwareCode {
        override val wireValue: String = "ok"
    }

    data object Busy : FirmwareCode {
        override val wireValue: String = "busy"
    }

    data object NotArmed : FirmwareCode {
        override val wireValue: String = "not_armed"
    }

    data object NotReferenced : FirmwareCode {
        override val wireValue: String = "not_referenced"
    }

    data object Stopped : FirmwareCode {
        override val wireValue: String = "stopped"
    }

    data object Stale : FirmwareCode {
        override val wireValue: String = "stale"
    }

    data object Range : FirmwareCode {
        override val wireValue: String = "range"
    }

    data object Invalid : FirmwareCode {
        override val wireValue: String = "invalid"
    }

    data object Storage : FirmwareCode {
        override val wireValue: String = "storage"
    }

    data object TimingFault : FirmwareCode {
        override val wireValue: String = "timing_fault"
    }

    data class Unknown(val raw: String) : FirmwareCode {
        override val wireValue: String get() = raw
    }

    companion object {
        fun fromWire(raw: String): FirmwareCode = when (raw) {
            Ok.wireValue -> Ok
            Busy.wireValue -> Busy
            NotArmed.wireValue -> NotArmed
            NotReferenced.wireValue -> NotReferenced
            Stopped.wireValue -> Stopped
            Stale.wireValue -> Stale
            Range.wireValue -> Range
            Invalid.wireValue -> Invalid
            Storage.wireValue -> Storage
            TimingFault.wireValue -> TimingFault
            else -> Unknown(raw)
        }
    }
}
