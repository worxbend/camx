package com.worxbend.camx.discovery

import java.io.IOException
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel

import kyo.*

/** One datagram. Parsing stays in `core`. */
final case class Datagram(payload: Chunk[Byte], sourceHost: String) derives CanEqual

/** Binds UDP 47800 for `window`, then closes the socket. Receive is non-blocking: a blocking receive pins a scheduler
  * worker, and a native image has no `ThreadMXBean` to replace that worker. The buffer is 2048 bytes so a beacon over
  * the parser limit is not cut down into a payload `core` would accept. The wildcard address also receives loopback.
  */
object UdpBeaconListener:
  private val Port             = 47800
  private val PollGap          = 20.millis
  private val MaxDatagramBytes = 2048

  def listen(window: Duration): Chunk[Datagram] < Async =
    Scope.run(Abort.run[IOException](session(window))).map(requireBound)

  private def session(window: Duration): Chunk[Datagram] < (Async & Scope & Abort[IOException]) =
    open.flatMap(channel => gather(channel, pollsIn(window)))

  private def requireBound(outcome: Result[IOException, Chunk[Datagram]]): Chunk[Datagram] < Async =
    outcome match
      case Result.Success(seen)  => seen
      case Result.Failure(error) => Abort.panic(error)
      case Result.Panic(defect)  => Abort.panic(defect)

  private def pollsIn(window: Duration): Int =
    val polls = window.toMillis / PollGap.toMillis
    if polls > Int.MaxValue then Int.MaxValue else Math.max(polls, 0L).toInt

  private def open: DatagramChannel < (Sync & Scope & Abort[IOException]) =
    Scope.acquire(Abort.catching[IOException](Sync.defer(bindWildcard)))

  private def bindWildcard: DatagramChannel =
    val channel = DatagramChannel.open(StandardProtocolFamily.INET)
    val _       = channel.setOption(StandardSocketOptions.SO_REUSEADDR, java.lang.Boolean.TRUE)
    val _       = channel.configureBlocking(false)
    val _       = channel.bind(new InetSocketAddress(Port))
    channel

  private def gather(
      channel: DatagramChannel,
      pollsLeft: Int,
  ): Chunk[Datagram] < (Async & Abort[IOException]) =
    val buffer = ByteBuffer.allocate(MaxDatagramBytes)
    Loop(pollsLeft, Chunk.empty[Datagram]) { (left, seen) =>
      if left <= 0 then Loop.done(seen)
      else
        readDatagram(channel, buffer).map {
          case Present(datagram) => Loop.continue(left - 1, seen.append(datagram))
          case Absent            => Async.sleep(PollGap).andThen(Loop.continue(left - 1, seen))
        }
    }

  private def readDatagram(
      channel: DatagramChannel,
      buffer: ByteBuffer,
  ): Maybe[Datagram] < (Sync & Abort[IOException]) =
    Abort.catching[IOException](Sync.defer(decode(channel, buffer)))

  private def decode(channel: DatagramChannel, buffer: ByteBuffer): Maybe[Datagram] =
    val _ = buffer.clear()
    Maybe(channel.receive(buffer)).map(source => copyOut(buffer, source))

  private def copyOut(buffer: ByteBuffer, source: java.net.SocketAddress): Datagram =
    val _     = buffer.flip()
    val bytes = new Array[Byte](buffer.remaining())
    val _     = buffer.get(bytes)
    Datagram(Chunk.from(bytes), hostOf(source))

  private def hostOf(source: java.net.SocketAddress): String =
    source match
      case inet: InetSocketAddress => numericHost(inet)
      case other                   => other.toString

  /** `getHostAddress` does not reverse-resolve. `getHostString` is the fallback when the address is unresolved. */
  private def numericHost(inet: InetSocketAddress): String =
    Maybe(inet.getAddress) match
      case Present(address) => address.getHostAddress
      case Absent           => inet.getHostString
