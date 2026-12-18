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

import cats.effect.{Async, Clock, Resource}
import cats.syntax.all.*
import fs2.Chunk
import org.http4s.client.Client
import org.http4s.{Query, Request, Uri}

/** Self-contained AWS Signature Version 4 signing, exposed as an http4s client
  * middleware, for IAM-protected OpenSearch domains (service `es`, or `aoss`
  * for the serverless flavour).
  *
  * The request body is buffered in memory to compute the payload hash, so this
  * is not suitable for streaming uploads.
  */
object AwsSigV4 {

  final case class Credentials(
      accessKeyId: String,
      secretAccessKey: String,
      sessionToken: Option[String]
  )

  object Credentials {
    def fromEnv: Option[Credentials] =
      (sys.env.get("AWS_ACCESS_KEY_ID"), sys.env.get("AWS_SECRET_ACCESS_KEY"))
        .mapN(Credentials(_, _, sys.env.get("AWS_SESSION_TOKEN")))
  }

  def middleware[F[_]: Async](
      credentials: Credentials,
      region: String,
      service: String
  )(client: Client[F]): Client[F] = Client { request =>
    val signed = for {
      body   <- request.body.compile.to(Chunk)
      now    <- Clock[F].realTime
      result <- Async[F].fromEither(
        signRequest(request, body, now.toSeconds, credentials, region, service)
          .leftMap(new RuntimeException(_))
      )
    } yield result
    Resource.eval(signed).flatMap(client.run)
  }

  private val Algorithm = "AWS4-HMAC-SHA256"

  private[elkfarm] def signRequest[F[_]](
      request: Request[F],
      body: Chunk[Byte],
      epochSecond: Long,
      credentials: Credentials,
      region: String,
      service: String
  ): Either[String, Request[F]] =
    request.uri.host match {
      case None =>
        Left(s"Cannot sign a request without a host: ${request.uri}")
      case Some(host) =>
        val (dateStamp, dateTime) = formatTimestamp(epochSecond)
        val payloadHash           = sha256Hex(body.toArray)
        val hostValue             = host.renderString +
          request.uri.port.fold("")(p => s":$p")
        val contentType = request.headers.headers
          .find(_.name.toString.equalsIgnoreCase("content-type"))
          .map(_.value)
        val headersToSign = normalizeHeaders(
          List(
            "host"                 -> hostValue,
            "x-amz-date"           -> dateTime,
            "x-amz-content-sha256" -> payloadHash
          ) ++ contentType.map("content-type" -> _)
            ++ credentials.sessionToken.map("x-amz-security-token" -> _)
        )
        val canonicalReq = canonicalRequest(
          request.method.name,
          canonicalPath(request.uri.path),
          canonicalQuery(request.uri.query),
          headersToSign,
          payloadHash
        )
        val credentialScope = scope(dateStamp, region, service)
        val sig             = signature(
          credentials.secretAccessKey,
          dateStamp,
          dateTime,
          region,
          service,
          canonicalReq
        )
        val auth = s"$Algorithm " +
          s"Credential=${credentials.accessKeyId}/$credentialScope, " +
          s"SignedHeaders=${headersToSign.map(_._1).mkString(";")}, " +
          s"Signature=$sig"
        val base = request
          .withBodyStream(fs2.Stream.chunk(body))
          .putHeaders(
            "Host"                 -> hostValue,
            "X-Amz-Date"           -> dateTime,
            "X-Amz-Content-SHA256" -> payloadHash,
            "Authorization"        -> auth
          )
        Right(
          credentials.sessionToken.fold(base)(t =>
            base.putHeaders("X-Amz-Security-Token" -> t)
          )
        )
    }

  private[elkfarm] def scope(
      dateStamp: String,
      region: String,
      service: String
  ): String = s"$dateStamp/$region/$service/aws4_request"

  private[elkfarm] def canonicalRequest(
      method: String,
      path: String,
      query: String,
      headers: List[(String, String)],
      payloadHash: String
  ): String = {
    val canonicalHeaders = headers.map { case (k, v) => s"$k:$v" }
    val signedHeaders    = headers.map(_._1).mkString(";")
    (List(method, path, query) ++ canonicalHeaders ++
      List("", signedHeaders, payloadHash)).mkString("\n")
  }

  private[elkfarm] def normalizeHeaders(
      headers: List[(String, String)]
  ): List[(String, String)] =
    headers
      .map { case (k, v) =>
        k.toLowerCase -> v.trim.replaceAll("[ \\t]+", " ")
      }
      .sortBy(_._1)

  private[elkfarm] def stringToSign(
      dateTime: String,
      credentialScope: String,
      canonicalReq: String
  ): String =
    List(Algorithm, dateTime, credentialScope, sha256Hex(utf8(canonicalReq)))
      .mkString("\n")

  private[elkfarm] def signingKey(
      secretAccessKey: String,
      dateStamp: String,
      region: String,
      service: String
  ): Array[Byte] =
    List(dateStamp, region, service, "aws4_request")
      .foldLeft(utf8("AWS4" + secretAccessKey)) { (key, part) =>
        hmacSha256(key, utf8(part))
      }

  private[elkfarm] def signature(
      secretAccessKey: String,
      dateStamp: String,
      dateTime: String,
      region: String,
      service: String,
      canonicalReq: String
  ): String = {
    val key = signingKey(secretAccessKey, dateStamp, region, service)
    val sts =
      stringToSign(dateTime, scope(dateStamp, region, service), canonicalReq)
    toHex(hmacSha256(key, utf8(sts)))
  }

  /** The canonical path is the path exactly as it goes on the wire, encoded
    * once more (the "double URI-encoding" all services except S3 expect): the
    * verifier re-encodes the path it received, so the client must too.
    */
  private[elkfarm] def canonicalPath(path: Uri.Path): String = {
    val rendered = path.toAbsolute.renderString
    uriEncode(if (rendered.isEmpty) "/" else rendered, preserveSlash = true)
  }

  private[elkfarm] def canonicalQuery(query: Query): String =
    query.multiParams.toVector
      .flatMap { case (k, vs) =>
        val values = if (vs.isEmpty) Seq("") else vs
        values.map(v => uriEncode(k) -> uriEncode(v))
      }
      .sorted
      .map { case (k, v) => s"$k=$v" }
      .mkString("&")

  private[elkfarm] def uriEncode(
      value: String,
      preserveSlash: Boolean = false
  ): String =
    utf8(value).map { b =>
      val c          = b.toInt.toChar
      val unreserved = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') ||
        (c >= '0' && c <= '9') || c == '-' || c == '.' || c == '_' ||
        c == '~' || (preserveSlash && c == '/')
      if (unreserved) c.toString else f"%%${b & 0xff}%02X"
    }.mkString

  private[elkfarm] def formatTimestamp(epochSecond: Long): (String, String) = {
    val days        = Math.floorDiv(epochSecond, 86400L)
    val secondOfDay = Math.floorMod(epochSecond, 86400L)
    val z           = days + 719468L
    val era         = Math.floorDiv(z, 146097L)
    val doe         = z - era * 146097L
    val yoe         = (doe - doe / 1460 + doe / 36524 - doe / 146097) / 365
    val doy         = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp          = (5 * doy + 2) / 153
    val day         = doy - (153 * mp + 2) / 5 + 1
    val month       = if (mp < 10) mp + 3 else mp - 9
    val year        = yoe + era * 400 + (if (month <= 2) 1 else 0)
    val dateStamp   = f"$year%04d$month%02d$day%02d"
    val hour        = secondOfDay / 3600
    val minute      = secondOfDay % 3600 / 60
    val second      = secondOfDay % 60
    (dateStamp, f"${dateStamp}T$hour%02d$minute%02d$second%02dZ")
  }

  private[elkfarm] def utf8(value: String): Array[Byte] =
    value.getBytes("UTF-8")

  private[elkfarm] def toHex(bytes: Array[Byte]): String =
    bytes.map(b => f"${b & 0xff}%02x").mkString

  private[elkfarm] def sha256Hex(message: Array[Byte]): String =
    toHex(sha256(message))

  /** RFC 2104 HMAC over the SHA-256 below. */
  private[elkfarm] def hmacSha256(
      key: Array[Byte],
      data: Array[Byte]
  ): Array[Byte] = {
    val padded = (if (key.length > 64) sha256(key) else key).padTo(64, 0.toByte)
    val inner  = sha256(padded.map(b => (b ^ 0x36).toByte) ++ data)
    sha256(padded.map(b => (b ^ 0x5c).toByte) ++ inner)
  }

  private val K = Array(
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1,
    0x923f82a4, 0xab1c5ed5, 0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3,
    0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174, 0xe49b69c1, 0xefbe4786,
    0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147,
    0x06ca6351, 0x14292967, 0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
    0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85, 0xa2bfe8a1, 0xa81a664b,
    0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a,
    0x5b9cca4f, 0x682e6ff3, 0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208,
    0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2
  )

  /** SHA-256 as specified by FIPS 180-4. Hashing is inherently stateful, so
    * this uses local mutation instead of the usual immutable style; nothing
    * escapes the function.
    */
  private[elkfarm] def sha256(message: Array[Byte]): Array[Byte] = {
    val totalLen = ((message.length + 8) / 64 + 1) * 64
    val block    = new Array[Byte](totalLen)
    System.arraycopy(message, 0, block, 0, message.length)
    block(message.length) = 0x80.toByte
    val bitLen = message.length.toLong * 8
    var i      = 0
    while (i < 8) {
      block(totalLen - 1 - i) = ((bitLen >>> (8 * i)) & 0xff).toByte
      i += 1
    }

    val h = Array(0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f,
      0x9b05688c, 0x1f83d9ab, 0x5be0cd19)
    val w      = new Array[Int](64)
    var offset = 0
    while (offset < totalLen) {
      var t = 0
      while (t < 16) {
        val j = offset + t * 4
        w(t) = ((block(j) & 0xff) << 24) | ((block(j + 1) & 0xff) << 16) |
          ((block(j + 2) & 0xff) << 8) | (block(j + 3) & 0xff)
        t += 1
      }
      while (t < 64) {
        val s0 = Integer.rotateRight(w(t - 15), 7) ^
          Integer.rotateRight(w(t - 15), 18) ^ (w(t - 15) >>> 3)
        val s1 = Integer.rotateRight(w(t - 2), 17) ^
          Integer.rotateRight(w(t - 2), 19) ^ (w(t - 2) >>> 10)
        w(t) = w(t - 16) + s0 + w(t - 7) + s1
        t += 1
      }

      var a  = h(0)
      var b  = h(1)
      var c  = h(2)
      var d  = h(3)
      var e  = h(4)
      var f  = h(5)
      var g  = h(6)
      var hh = h(7)
      var r  = 0
      while (r < 64) {
        val bigS1 = Integer.rotateRight(e, 6) ^ Integer.rotateRight(e, 11) ^
          Integer.rotateRight(e, 25)
        val ch    = (e & f) ^ (~e & g)
        val temp1 = hh + bigS1 + ch + K(r) + w(r)
        val bigS0 = Integer.rotateRight(a, 2) ^ Integer.rotateRight(a, 13) ^
          Integer.rotateRight(a, 22)
        val maj   = (a & b) ^ (a & c) ^ (b & c)
        val temp2 = bigS0 + maj
        hh = g
        g = f
        f = e
        e = d + temp1
        d = c
        c = b
        b = a
        a = temp1 + temp2
        r += 1
      }
      h(0) += a
      h(1) += b
      h(2) += c
      h(3) += d
      h(4) += e
      h(5) += f
      h(6) += g
      h(7) += hh
      offset += 64
    }

    h.flatMap { word =>
      Array(
        (word >>> 24).toByte,
        (word >>> 16).toByte,
        (word >>> 8).toByte,
        word.toByte
      )
    }
  }
}
