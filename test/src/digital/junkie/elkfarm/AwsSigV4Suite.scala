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

import cats.effect.IO
import fs2.Chunk
import munit.CatsEffectSuite
import org.http4s.{Method, Request, Uri}

/** Verifies the SigV4 building blocks against the published vectors: FIPS 180-4
  * / RFC 2104 test values for the primitives and the worked IAM `ListUsers`
  * example from the AWS Signature Version 4 documentation.
  */
class AwsSigV4Suite extends CatsEffectSuite {

  private val secret = "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY"

  private val emptyPayloadHash =
    "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

  test("sha256 matches the FIPS 180-4 vectors") {
    assertEquals(AwsSigV4.sha256Hex(Array.emptyByteArray), emptyPayloadHash)
    assertEquals(
      AwsSigV4.sha256Hex(AwsSigV4.utf8("abc")),
      "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    )
    val tripleBlock = AwsSigV4.utf8("a" * 150)
    assertEquals(AwsSigV4.sha256(tripleBlock).length, 32)
  }

  test("hmacSha256 matches the known vector") {
    val mac = AwsSigV4.hmacSha256(
      AwsSigV4.utf8("key"),
      AwsSigV4.utf8("The quick brown fox jumps over the lazy dog")
    )
    assertEquals(
      AwsSigV4.toHex(mac),
      "f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8"
    )
  }

  test("signingKey matches the AWS documentation example") {
    val key = AwsSigV4.signingKey(secret, "20150830", "us-east-1", "iam")
    assertEquals(
      AwsSigV4.toHex(key),
      "c4afb1cc5771d871763a393e44b703571b55cc28424d1a5e86da6ed3c154a4b9"
    )
  }

  test("canonical request and signature match the AWS IAM example") {
    val headers = List(
      "content-type" -> "application/x-www-form-urlencoded; charset=utf-8",
      "host"         -> "iam.amazonaws.com",
      "x-amz-date"   -> "20150830T123600Z"
    )
    val canonicalReq = AwsSigV4.canonicalRequest(
      method = "GET",
      path = "/",
      query = "Action=ListUsers&Version=2010-05-08",
      headers = headers,
      payloadHash = emptyPayloadHash
    )
    assertEquals(
      AwsSigV4.sha256Hex(AwsSigV4.utf8(canonicalReq)),
      "f536975d06c0309214f805bb90ccff089219ecd68b2577efef23edd43b7e1a59"
    )
    assertEquals(
      AwsSigV4.stringToSign(
        "20150830T123600Z",
        AwsSigV4.scope("20150830", "us-east-1", "iam"),
        canonicalReq
      ),
      List(
        "AWS4-HMAC-SHA256",
        "20150830T123600Z",
        "20150830/us-east-1/iam/aws4_request",
        "f536975d06c0309214f805bb90ccff089219ecd68b2577efef23edd43b7e1a59"
      ).mkString("\n")
    )
    assertEquals(
      AwsSigV4.signature(
        secret,
        "20150830",
        "20150830T123600Z",
        "us-east-1",
        "iam",
        canonicalReq
      ),
      "5d672d79c15b13162d9279b0855cfba6789a8edb4c82c400e06b5924a6f2b5d7"
    )
  }

  test("formatTimestamp renders concise UTC date and date-time") {
    assertEquals(
      AwsSigV4.formatTimestamp(1440938160L),
      ("20150830", "20150830T123600Z")
    )
    assertEquals(AwsSigV4.formatTimestamp(0L), ("19700101", "19700101T000000Z"))
    assertEquals(
      AwsSigV4.formatTimestamp(1709251199L),
      ("20240229", "20240229T235959Z")
    )
  }

  test("uriEncode leaves unreserved characters and encodes the rest") {
    assertEquals(AwsSigV4.uriEncode("AZaz09-._~"), "AZaz09-._~")
    assertEquals(AwsSigV4.uriEncode("a b:c/d"), "a%20b%3Ac%2Fd")
    assertEquals(AwsSigV4.uriEncode("a/b", preserveSlash = true), "a/b")
    assertEquals(AwsSigV4.uriEncode("é"), "%C3%A9")
  }

  test("canonicalPath double-encodes the rendered path") {
    val uri = Uri.unsafeFromString(
      "https://example.amazonaws.com/documents%20and%20settings"
    )
    assertEquals(
      AwsSigV4.canonicalPath(uri.path),
      "/documents%2520and%2520settings"
    )
    assertEquals(AwsSigV4.canonicalPath(Uri.Path.empty), "/")
    val tasks = Uri.unsafeFromString("https://h/_tasks/abc:123")
    assertEquals(AwsSigV4.canonicalPath(tasks.path), "/_tasks/abc%3A123")
  }

  test("canonicalQuery sorts and strictly encodes parameters") {
    val uri = Uri.unsafeFromString("https://h/?Param2=value2&Param1=value1")
    assertEquals(
      AwsSigV4.canonicalQuery(uri.query),
      "Param1=value1&Param2=value2"
    )
    val spaced = Uri
      .unsafeFromString("https://h/")
      .withQueryParam("q", "a b")
    assertEquals(AwsSigV4.canonicalQuery(spaced.query), "q=a%20b")
    assertEquals(
      AwsSigV4.canonicalQuery(Uri.unsafeFromString("https://h/").query),
      ""
    )
  }

  test("signRequest signs the expected headers") {
    val request = Request[IO](
      Method.GET,
      Uri.unsafeFromString(
        "https://example.amazonaws.com/?Param2=value2&Param1=value1"
      )
    )
    val credentials =
      AwsSigV4.Credentials("AKIDEXAMPLE", secret, sessionToken = None)
    val signed = AwsSigV4
      .signRequest(
        request,
        Chunk.empty,
        1440938160L,
        credentials,
        "us-east-1",
        "service"
      )
      .fold(fail(_), identity)

    def header(name: String): Option[String] =
      signed.headers.headers
        .find(_.name.toString.equalsIgnoreCase(name))
        .map(_.value)

    assertEquals(header("X-Amz-Date"), Some("20150830T123600Z"))
    assertEquals(header("X-Amz-Content-SHA256"), Some(emptyPayloadHash))
    assertEquals(header("Host"), Some("example.amazonaws.com"))
    assertEquals(header("X-Amz-Security-Token"), None)
    val auth = header("Authorization").getOrElse(fail("missing Authorization"))
    val expectedPrefix = "AWS4-HMAC-SHA256 " +
      "Credential=AKIDEXAMPLE/20150830/us-east-1/service/aws4_request, " +
      "SignedHeaders=host;x-amz-content-sha256;x-amz-date, Signature="
    assert(auth.startsWith(expectedPrefix), auth)
    assertEquals(auth.length, expectedPrefix.length + 64)
  }

  test("signRequest signs content-type and the session token when present") {
    val request = Request[IO](
      Method.POST,
      Uri.unsafeFromString("https://example.amazonaws.com/_aliases")
    ).putHeaders("Content-Type" -> "application/json")
    val credentials =
      AwsSigV4.Credentials("AKIDEXAMPLE", secret, Some("the-token"))
    val signed = AwsSigV4
      .signRequest(
        request,
        Chunk.empty,
        1440938160L,
        credentials,
        "us-east-1",
        "es"
      )
      .fold(fail(_), identity)
    val auth = signed.headers.headers
      .find(_.name.toString.equalsIgnoreCase("authorization"))
      .map(_.value)
      .getOrElse(fail("missing Authorization"))
    assert(
      auth.contains(
        "SignedHeaders=content-type;host;x-amz-content-sha256;x-amz-date;" +
          "x-amz-security-token,"
      ),
      auth
    )
  }

  test("signRequest rejects a request without a host") {
    val request     = Request[IO](Method.GET, Uri.unsafeFromString("/relative"))
    val credentials = AwsSigV4.Credentials("AKIDEXAMPLE", secret, None)
    assert(
      AwsSigV4
        .signRequest(request, Chunk.empty, 0L, credentials, "us-east-1", "es")
        .isLeft
    )
  }
}
