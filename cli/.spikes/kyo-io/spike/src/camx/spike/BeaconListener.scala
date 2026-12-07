package camx.spike

import java.io.IOException
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.charset.StandardCharsets

import kyo.*

/** Listens for discovery beacons on a non-blocking channel polled from a fiber. A blocking `receive` would pin a
  * scheduler worker, and the scheduler's blocked-thread compensation needs `ThreadMXBean`, which native images lack.
  */
object BeaconListener:
  val Port: Int                    = 47800
  private val PollInterval         = 100.millis
  private val MaxDatagramBytes     = 512
  private val PollsPerSecond       = 10

  def listen(seconds: Int)(using Frame): Chunk[Sighting] < (Async & Scope & Abort[IOException]) =
    open.map { channel =>
      val buffer = ByteBuffer.allocate(MaxDatagramBytes)
      Loop(seconds * PollsPerSecond, Chunk.empty[Sighting]) { (pollsLeft, seen) =>
        if pollsLeft <= 0 then Loop.done(seen)
        else
          receive(channel, buffer).map {
            case Present(sighting) => Loop.continue(pollsLeft, seen.append(sighting))
            case Absent            => Async.sleep(PollInterval).andThen(Loop.continue(pollsLeft - 1, seen))
          }
      }
    }

  private def open(using Frame): DatagramChannel < (Sync & Scope & Abort[IOException]) =
    Scope.acquire(Abort.catching[IOException](Sync.defer {
      val channel = DatagramChannel.open(StandardProtocolFamily.INET)
      channel.setOption(StandardSocketOptions.SO_REUSEADDR, java.lang.Boolean.TRUE)
      channel.configureBlocking(false)
      channel.bind(InetSocketAddress(Port))
    }))

  /** One pending datagram, or `Absent` when none has arrived. Undecodable datagrams are reported, then skipped. */
  private def receive(channel: DatagramChannel, buffer: ByteBuffer)(using
      Frame
  ): Maybe[Sighting] < (Sync & Abort[IOException]) =
    Abort.catching[IOException](Sync.defer {
      buffer.clear()
      Maybe(channel.receive(buffer)).map { from =>
        buffer.flip()
        (from, StandardCharsets.UTF_8.decode(buffer).toString)
      }
    }).map {
      case Absent                => Absent
      case Present((from, text)) =>
        Json.decode[Beacon](text) match
          case Result.Success(beacon) => Present(Sighting(addressOf(from), beacon))
          case Result.Failure(error)  =>
            Console.printLineErr(s"undecodable datagram from ${addressOf(from)}: ${error.getMessage}").andThen(Absent)
          case Result.Panic(defect) => Abort.panic(defect)
    }

  private def addressOf(from: java.net.SocketAddress): String = from match
    case inet: InetSocketAddress => inet.getAddress.getHostAddress
    case other                   => other.toString
end BeaconListener
