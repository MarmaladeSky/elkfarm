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

import cats.data.Validated
import munit.CatsEffectSuite

class AuthSuite extends CatsEffectSuite {

  test("parseAuth yields no auth when neither option is given") {
    assertEquals(Main.parseAuth(None, None), Validated.valid(None))
  }

  test("parseAuth yields SigV4 when the method and region are given") {
    assertEquals(
      Main.parseAuth(Some("sigv4"), Some("eu-west-1")),
      Validated.valid(Some(Main.AuthSigV4("eu-west-1")))
    )
    assertEquals(
      Main.parseAuth(Some(" SigV4 "), Some("eu-west-1")),
      Validated.valid(Some(Main.AuthSigV4("eu-west-1")))
    )
  }

  test("parseAuth rejects sigv4 without a region") {
    assert(Main.parseAuth(Some("sigv4"), None).isInvalid)
  }

  test("parseAuth rejects a region without a method") {
    assert(Main.parseAuth(None, Some("eu-west-1")).isInvalid)
  }

  test("parseAuth rejects an unknown method") {
    assert(Main.parseAuth(Some("basic"), Some("eu-west-1")).isInvalid)
  }
}
