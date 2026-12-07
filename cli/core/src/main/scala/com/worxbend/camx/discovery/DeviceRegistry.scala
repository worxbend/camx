package com.worxbend.camx.discovery

import java.time.Instant

import com.worxbend.camx.protocol.Port

import kyo.Chunk

/** A camera the user can connect to. Manual entries have no `lastSeen` and do not expire. */
final case class FoundDevice(
    key: String,
    name: String,
    host: String,
    port: Port,
    firmware: String,
    lastSeen: Option[Instant],
) derives CanEqual:
  def baseUrl: String =
    if port == Port.Http then s"http://$host"
    else s"http://$host:${port.toInt}"

/** Beacon devices sorted by name, then manual devices in insertion order. */
final case class DeviceRegistry private (
    private val beacons: Chunk[FoundDevice],
    private val manuals: Chunk[FoundDevice],
) derives CanEqual:
  def devices: Chunk[FoundDevice] =
    beacons.sortBy(_.name).concat(manuals)

  def onBeacon(beacon: Beacon, now: Instant): DeviceRegistry =
    val seen = FoundDevice(
      key = beacon.id.text,
      name = beacon.name,
      host = beacon.host,
      port = beacon.port,
      firmware = beacon.firmware,
      lastSeen = Some(now),
    )
    copy(beacons = replace(beacons, seen))

  def addManual(host: String, port: Port): DeviceRegistry =
    val added = FoundDevice(
      key = s"ip:$host:${port.toInt}",
      name = host,
      host = host,
      port = port,
      firmware = "",
      lastSeen = None,
    )
    copy(manuals = replace(manuals, added))

  def removeManual(key: String): DeviceRegistry =
    copy(manuals = manuals.filter(_.key != key))

  /** Kept when `now - lastSeen` is under 5 seconds. Dropped at 5000 ms. Manual devices stay. */
  def expire(now: Instant): DeviceRegistry =
    copy(beacons = beacons.filter(device => !isExpired(device, now)))

  private def isExpired(device: FoundDevice, now: Instant): Boolean =
    device.lastSeen match
      case Some(seen) =>
        java.time.Duration.between(seen, now).compareTo(DeviceRegistry.BeaconExpiry) >= 0
      case None       =>
        false

  private def replace(devices: Chunk[FoundDevice], device: FoundDevice): Chunk[FoundDevice] =
    if devices.exists(_.key == device.key) then
      devices.map(current => if current.key == device.key then device else current)
    else devices.appended(device)

object DeviceRegistry:
  private[discovery] val BeaconExpiry: java.time.Duration = java.time.Duration.ofMillis(5000)

  val empty: DeviceRegistry = DeviceRegistry(Chunk.empty, Chunk.empty)
