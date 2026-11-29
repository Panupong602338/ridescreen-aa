// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.zanderp.opencfmoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ThaiFuelPriceTest {
    // Shape of https://oil-price.bangchak.co.th/ApiOilPrice2/th (OilList is a JSON string).
    private val body = """[{"OilRemark2":"ราคามีผล ณ วันที่ 26 พ.ย. 69","OilList":"[{\"OilName\":\"ดีเซล B20\",\"PriceToday\":32.90},{\"OilName\":\"แก๊สโซฮอล์ E20 S EVO\",\"PriceToday\":29.60},{\"OilName\":\"แก๊สโซฮอล์ 91 S EVO\",\"PriceToday\":37.07},{\"OilName\":\"แก๊สโซฮอล์ 95 S EVO\",\"PriceToday\":37.44}]"}]"""

    @Test fun parsesFeed() {
        val b = ThaiFuelPrice.parse(body, 1L)
        assertEquals(4, b.prices.size)
        assertEquals("ราคามีผล ณ วันที่ 26 พ.ย. 69", b.effective)
        assertEquals(37.44, b.prices.last().today, 0.001)
    }

    @Test fun matchesByOctane() {
        val p = ThaiFuelPrice.parse(body, 1L).prices
        assertEquals(37.44, ThaiFuelPrice.match(p, "แก๊สโซฮอล์ 95")!!.today, 0.001)
        assertEquals(37.07, ThaiFuelPrice.match(p, "แก๊สโซฮอล์ 91 S EVO")!!.today, 0.001)
        assertEquals(29.60, ThaiFuelPrice.match(p, "E20")!!.today, 0.001)
        assertNull(ThaiFuelPrice.match(p, "NGV"))
    }
}
