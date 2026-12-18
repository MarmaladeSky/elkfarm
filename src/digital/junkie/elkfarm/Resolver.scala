/*
 * Copyright 2026 David Akermann
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package digital.junkie.elkfarm

import cats.Monad
import cats.effect.Async
import cats.effect.std.Random
import cats.effect.syntax.all.*
import cats.syntax.all.*
import com.comcast.ip4s.*
import fs2.Chunk
import fs2.io.file.{Files, Path}
import fs2.io.net.Network

import java.io.EOFException
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import scala.concurrent.duration.*

/** Name resolution with glibc's semantics, for the static musl binary. musl
  * resolver is unusable in environment with multiple nameservers
  */
object Resolver {

  final case class ResolvConf(
      nameservers: List[IpAddress],
      timeout: FiniteDuration,
      attempts: Int
  )

  object ResolvConf {
    val default: ResolvConf = ResolvConf(Nil, 5.seconds, 2)

    def parse(lines: List[String]): ResolvConf =
      lines.map(_.trim).foldLeft(default) { (conf, line) =>
        line.split("\\s+").toList match {
          case "nameserver" :: address :: _ =>
            IpAddress
              .fromString(address)
              .fold(conf)(ip => conf.copy(nameservers = conf.nameservers :+ ip))
          case "options" :: options =>
            options.foldLeft(conf) {
              case (c, s"timeout:$n") =>
                n.toIntOption.fold(c)(t => c.copy(timeout = t.seconds))
              case (c, s"attempts:$n") =>
                n.toIntOption.fold(c)(a => c.copy(attempts = a))
              case (c, _) => c
            }
          case _ => conf
        }
      }
  }

  def hostsEntry(lines: List[String], name: Hostname): Option[IpAddress] =
    lines.iterator
      .map(_.takeWhile(_ != '#').trim.split("\\s+").toList)
      .collectFirst {
        case address :: names
            if names.exists(_.equalsIgnoreCase(name.toString)) =>
          address
      }
      .flatMap(IpAddress.fromString)

  final case class MalformedReply(detail: String) extends Exception(detail)

  /** The wire format of RFC 1035, reduced to what a stub resolver needs. */
  object Message {
    val A: Int    = 1
    val AAAA: Int = 28

    sealed trait Answer

    object Answer {
      final case class Addresses(addresses: List[IpAddress]) extends Answer
      case object NameError                                  extends Answer
      final case class Failure(rcode: Int)                   extends Answer
    }

    def query(id: Int, name: Hostname, recordType: Int): Array[Byte] = {
      val header = List(id >> 8, id, 0x01, 0x00, 0, 1, 0, 0, 0, 0, 0, 0)
      val qname  = name.labels.flatMap { label =>
        val bytes = label.toString.getBytes(StandardCharsets.US_ASCII).toList
        bytes.length :: bytes.map(_.toInt)
      }
      val question = List(recordType >> 8, recordType, 0, 1)
      (header ++ qname ++ (0 :: question)).map(_.toByte).toArray
    }

    def decode(id: Int, bytes: Array[Byte]): Either[String, Answer] = {
      def u8(i: Int): Either[String, Int] =
        if (i >= 0 && i < bytes.length) Right(bytes(i) & 0xff)
        else Left("truncated reply")

      def u16(i: Int): Either[String, Int] =
        (u8(i), u8(i + 1)).mapN((hi, lo) => (hi << 8) | lo)

      def endOfName(offset: Int): Either[String, Int] =
        u8(offset).flatMap { len =>
          if (len == 0) Right(offset + 1)
          else if ((len & 0xc0) == 0xc0) Right(offset + 2)
          else endOfName(offset + 1 + len)
        }

      def skipQuestions(offset: Int, count: Int): Either[String, Int] =
        if (count == 0) Right(offset)
        else endOfName(offset).flatMap(end => skipQuestions(end + 4, count - 1))

      def addresses(
          offset: Int,
          count: Int,
          acc: List[IpAddress]
      ): Either[String, List[IpAddress]] =
        if (count == 0) Right(acc.reverse)
        else
          for {
            typeAt     <- endOfName(offset)
            recordType <- u16(typeAt)
            rdLength   <- u16(typeAt + 8)
            rdata = typeAt + 10
            _ <- Either.cond(
              rdata + rdLength <= bytes.length,
              (),
              "truncated reply"
            )
            isAddress =
              (recordType == A && rdLength == 4) ||
                (recordType == AAAA && rdLength == 16)
            address = Option
              .when(isAddress)(bytes.slice(rdata, rdata + rdLength))
              .flatMap(IpAddress.fromBytes)
            found = address.fold(acc)(_ :: acc)
            rest <- addresses(rdata + rdLength, count - 1, found)
          } yield rest

      for {
        replyId <- u16(0)
        _       <- Either.cond(replyId == id, (), "reply id mismatch")
        flags   <- u16(2)
        qdCount <- u16(4)
        anCount <- u16(6)
        answer  <- (flags & 0xf) match {
          case 0 =>
            skipQuestions(12, qdCount)
              .flatMap(addresses(_, anCount, Nil))
              .map(Answer.Addresses(_))
          case 3     => Right(Answer.NameError)
          case rcode => Right(Answer.Failure(rcode))
        }
      } yield answer
    }
  }

  sealed trait Outcome

  object Outcome {
    final case class Found(address: IpAddress) extends Outcome
    case object NoSuchName                     extends Outcome
    case object Unanswered                     extends Outcome
  }

  /** glibc's walk: the servers in order, `attempts` rounds of them, and the
    * first server that answers settles the name, positively or not. Servers
    * that fail or time out are skipped.
    */
  def walk[F[_]: Monad](conf: ResolvConf)(
      ask: (IpAddress, Int) => F[Either[Throwable, Message.Answer]]
  ): F[Outcome] = {
    import Message.Answer.*
    import Outcome.*

    def settle(server: IpAddress, recordType: Int): F[Outcome] =
      ask(server, recordType).flatMap {
        case Right(Addresses(address :: _)) =>
          Monad[F].pure[Outcome](Found(address))
        case Right(Addresses(Nil)) if recordType == Message.A =>
          settle(server, Message.AAAA)
        case Right(Addresses(Nil)) | Right(NameError) =>
          Monad[F].pure[Outcome](NoSuchName)
        case Right(Failure(_)) | Left(_) =>
          Monad[F].pure[Outcome](Unanswered)
      }

    def round(servers: List[IpAddress]): F[Outcome] = servers match {
      case Nil            => Monad[F].pure[Outcome](Unanswered)
      case server :: rest =>
        settle(server, Message.A).flatMap {
          case Unanswered => round(rest)
          case settled    => Monad[F].pure(settled)
        }
    }

    def rounds(remaining: Int): F[Outcome] =
      if (remaining <= 0) Monad[F].pure[Outcome](Unanswered)
      else
        round(conf.nameservers).flatMap {
          case Unanswered => rounds(remaining - 1)
          case settled    => Monad[F].pure(settled)
        }

    rounds(conf.attempts)
  }

  /** One query over TCP (RFC 7766): a length-prefixed message each way. */
  def exchange[F[_]: Async: Network](
      server: IpAddress,
      timeout: FiniteDuration,
      query: Array[Byte]
  ): F[Array[Byte]] =
    Network[F]
      .connect(SocketAddress(server, port"53"))
      .use { socket =>
        val length = Chunk((query.length >> 8).toByte, query.length.toByte)
        for {
          _      <- socket.write(length ++ Chunk.array(query))
          prefix <- socket.readN(2)
          reply  <- prefix.toList match {
            case hi :: lo :: Nil =>
              socket.readN(((hi & 0xff) << 8) | (lo & 0xff))
            case _ =>
              Async[F].raiseError(new EOFException("closed before answering"))
          }
        } yield reply.toArray
      }
      .timeout(timeout)

  def ask[F[_]: Async: Network](conf: ResolvConf, name: Hostname)(
      server: IpAddress,
      recordType: Int
  ): F[Either[Throwable, Message.Answer]] =
    (for {
      random <- Random.scalaUtilRandom[F]
      id     <- random.nextIntBounded(0x10000)
      query = Message.query(id, name, recordType)
      reply  <- exchange(server, conf.timeout, query)
      answer <- Async[F].fromEither(
        Message.decode(id, reply).leftMap(MalformedReply(_))
      )
    } yield answer).attempt

  def resolve[F[_]: Async: Network](name: Hostname): F[IpAddress] =
    for {
      hosts   <- lines[F]("/etc/hosts")
      conf    <- lines[F]("/etc/resolv.conf").map(ResolvConf.parse)
      address <- hostsEntry(hosts, name) match {
        case Some(known) => known.pure[F]
        case None        =>
          walk(conf)(ask(conf, name)).flatMap {
            case Outcome.Found(found) => found.pure[F]
            case Outcome.NoSuchName   =>
              Async[F].raiseError(new UnknownHostException(name.toString))
            case Outcome.Unanswered => Dns.forAsync[F].resolve(name)
          }
      }
    } yield address

  def address[F[_]: Async: Network](host: Host): F[IpAddress] = host match {
    case ip: IpAddress  => ip.pure[F]
    case name: Hostname => resolve(name)
    case idn: IDN       => resolve(idn.hostname)
  }

  def lines[F[_]: Async](path: String): F[List[String]] =
    Files
      .forAsync[F]
      .readUtf8Lines(Path(path))
      .compile
      .toList
      .handleError(_ => Nil)
}
