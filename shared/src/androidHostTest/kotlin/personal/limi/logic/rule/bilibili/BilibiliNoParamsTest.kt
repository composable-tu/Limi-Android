package personal.limi.logic.rule.bilibili

import io.ktor.http.Url
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import personal.limi.logic.rules.bilibili.UnsupportedURLException
import personal.limi.logic.rules.bilibili.processBilibiliNoParamsUrl

class BilibiliNoParamsTest {

  @Test
  fun stripsTrackingParamsAndDefaultPageOne() {
    val url =
      Url(
        "https://www.bilibili.com/video/BV1xx411c7mD?spm_id_from=333.1007&vd_source=abc&p=1&t=30",
      )
    assertEquals(
      "https://www.bilibili.com/video/BV1xx411c7mD?t=30",
      processBilibiliNoParamsUrl(url).toString(),
    )
  }

  @Test
  fun preservesNonDefaultPageAndWhitelistedParams() {
    val url =
      Url(
        "https://m.bilibili.com/video/BV1xx411c7mD?p=2&t=45&start_progress=1200&business_id=9&vd_source=x",
      )
    assertEquals(
      "https://m.bilibili.com/video/BV1xx411c7mD?p=2&t=45&start_progress=1200&business_id=9",
      processBilibiliNoParamsUrl(url).toString(),
    )
  }

  @Test
  fun preservesMultiValuePageParamWhenNotOnlyOne() {
    val url = Url("https://www.bilibili.com/video/BV1xx411c7mD?p=1&p=2&vd_source=x")
    assertEquals(
      "https://www.bilibili.com/video/BV1xx411c7mD?p=1&p=2",
      processBilibiliNoParamsUrl(url).toString(),
    )
  }

  @Test
  fun acceptsUppercaseHost() {
    val url = Url("https://WWW.BILIBILI.COM/video/BV1xx411c7mD?spm_id_from=333&t=10")
    assertEquals(
      "https://WWW.BILIBILI.COM/video/BV1xx411c7mD?t=10",
      processBilibiliNoParamsUrl(url).toString(),
    )
  }

  @Test
  fun rejectsNonBilibiliHost() {
    assertThrows(UnsupportedURLException::class.java) {
      processBilibiliNoParamsUrl(Url("https://example.com/video/BV1xx411c7mD?t=10"))
    }
  }
}
