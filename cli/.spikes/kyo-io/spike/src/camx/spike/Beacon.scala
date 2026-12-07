package camx.spike

import kyo.*
import kyo.schema.*

/** The discovery datagram. `api_minor` is absent on 1.0.0 firmware. */
final case class Beacon(
    camx: Int,
    model: String,
    name: String,
    id: String,
    fw: String,
    api: Int,
    @rename("api_minor") apiMinor: Maybe[Int],
    http: Int,
) derives Schema,
      CanEqual

/** A beacon and the address it came from; the address is the device's, the beacon carries none. */
final case class Sighting(source: String, beacon: Beacon)
