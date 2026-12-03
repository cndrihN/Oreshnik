package com.cndrih.oreshnik.network

/**
 * User-configurable, hard-bounded retention for the root packet-capture ring.
 *
 * The PCAP ring and packet-event text ring are separate. Event text contains packet metadata
 * only; full packet bytes remain in the local root-only PCAP ring.
 */
data class TrafficCaptureLimits(
    val pcapFileMiB: Int = 4,
    val pcapFileCount: Int = 2,
    val eventFileMiB: Int = 1,
    val eventFileCount: Int = 2
) {
    init {
        require(pcapFileMiB in MIN_PCAP_FILE_MIB..MAX_PCAP_FILE_MIB) {
            "Each PCAP file must be between $MIN_PCAP_FILE_MIB and $MAX_PCAP_FILE_MIB MiB."
        }
        require(pcapFileCount in MIN_PCAP_FILES..MAX_PCAP_FILES) {
            "PCAP rotation must contain $MIN_PCAP_FILES to $MAX_PCAP_FILES files."
        }
        require(eventFileMiB in MIN_EVENT_FILE_MIB..MAX_EVENT_FILE_MIB) {
            "Each event log must be between $MIN_EVENT_FILE_MIB and $MAX_EVENT_FILE_MIB MiB."
        }
        require(eventFileCount in MIN_EVENT_FILES..MAX_EVENT_FILES) {
            "Event log rotation must contain $MIN_EVENT_FILES to $MAX_EVENT_FILES files."
        }
        require(totalMiB <= MAX_TOTAL_MIB) {
            "Combined PCAP and event log retention cannot exceed $MAX_TOTAL_MIB MiB."
        }
    }

    val pcapMaxMiB: Int get() = pcapFileMiB * pcapFileCount
    val eventMaxMiB: Int get() = eventFileMiB * eventFileCount
    val totalMiB: Int get() = pcapMaxMiB + eventMaxMiB
    val eventFileBytes: Int get() = eventFileMiB * 1024 * 1024

    companion object {
        const val MIN_PCAP_FILE_MIB = 1
        const val MAX_PCAP_FILE_MIB = 32
        const val MIN_PCAP_FILES = 2
        const val MAX_PCAP_FILES = 4
        const val MIN_EVENT_FILE_MIB = 1
        const val MAX_EVENT_FILE_MIB = 4
        const val MIN_EVENT_FILES = 2
        const val MAX_EVENT_FILES = 8
        const val MAX_TOTAL_MIB = 128
        val DEFAULT = TrafficCaptureLimits()
    }
}
