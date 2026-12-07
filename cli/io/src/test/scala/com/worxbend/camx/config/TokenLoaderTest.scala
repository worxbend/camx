package com.worxbend.camx.config

import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

import com.worxbend.camx.protocol.ApiToken

import kyo.*
import kyo.AllowUnsafe.embrace.danger

import munit.FunSuite

final class TokenLoaderTest extends FunSuite:
  private val Secret = "test-token"

  test("env wins over credentials text"):
    val loaded = must(TokenLoader.fromSources(Some(Secret), Some("""API_TOKEN[] = "file-token"""")))
    assertEquals(loaded, issued(Secret))
    assert(!loaded.toString.contains(Secret))
    assert(!loaded.toString.contains("file-token"))

  test("an empty env is absent and the file token is used"):
    val loaded = must(TokenLoader.fromSources(Some(""), Some(s"""API_TOKEN[] = "$Secret";""")))
    assertEquals(loaded, issued(Secret))

  test("an empty capture is absent"):
    assertEquals(TokenLoader.fromSources(None, Some("API_TOKEN[] = \"\"")), Left(ConfigError.TokenMissing))

  test("text without a declaration is absent"):
    assertEquals(TokenLoader.fromSources(None, Some("no declaration")), Left(ConfigError.TokenMissing))

  test("both sources absent is TokenMissing"):
    assertEquals(TokenLoader.fromSources(None, None), Left(ConfigError.TokenMissing))

  test("an empty env and no file text is TokenMissing"):
    assertEquals(TokenLoader.fromSources(Some(""), None), Left(ConfigError.TokenMissing))

  test("a missing credentials file is absent"):
    val dir = Files.createTempDirectory("camx-token")
    try
      val path = dir.resolve("credentials.h")
      assertEquals(run(TokenLoader.readText(path)), Right(None))
    finally discard(Files.deleteIfExists(dir))

  test("readText returns the file text"):
    val path = Files.createTempFile("camx-cred", ".h")
    try
      val text = s"""API_TOKEN[] = "$Secret""""
      discard(Files.writeString(path, text))
      assertEquals(run(TokenLoader.readText(path)), Right(Some(text)))
    finally discard(Files.deleteIfExists(path))

  test("an unreadable credentials file is the exception class and not the bytes"):
    val path = Files.createTempFile("camx-cred", ".h")
    try
      discard(Files.writeString(path, s"""API_TOKEN[] = "$Secret""""))
      discard(Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("---------")))
      run(TokenLoader.readText(path)) match
        case Left(ConfigError.CredentialsUnreadable(found, exceptionClass)) =>
          assertEquals(found.toString, path.toString)
          assertEquals(exceptionClass, "java.nio.file.AccessDeniedException")
          assert(!exceptionClass.contains(Secret))
        case other                                                          =>
          fail(other.getClass.getName)
    finally
      discard(Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------")))
      discard(Files.deleteIfExists(path))

  test("token toString has no secret"):
    val loaded = must(TokenLoader.fromSources(Some(Secret), None))
    assertEquals(loaded.toString, "ApiToken(<redacted>)")
    assert(!loaded.toString.contains(Secret))

  private def must(loaded: Either[ConfigError, ApiToken]): ApiToken =
    loaded.fold(error => fail(error.toString), identity)

  private def issued(raw: String): ApiToken =
    ApiToken.fromUntrusted(raw).fold(error => fail(error.toString), identity)

  private def run[A](effect: A < Sync): A =
    val program = Async.sleep(Duration.Zero).andThen(effect)
    KyoApp.Unsafe.runAndBlock(5.seconds)(program) match
      case Result.Success(value) => value
      case Result.Failure(error) => fail(error.getClass.getName)
      case Result.Panic(defect)  => fail(defect.getClass.getName)

  private def discard(ignored: Any): Unit =
    val _ = ignored
