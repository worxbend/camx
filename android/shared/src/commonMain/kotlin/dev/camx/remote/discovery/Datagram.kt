package dev.camx.remote.discovery

/** A received UDP payload and the address it came from. */
class Datagram(val payload: ByteArray, val sourceHost: String)
