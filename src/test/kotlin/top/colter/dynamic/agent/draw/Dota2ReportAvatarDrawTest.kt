package top.colter.dynamic.agent.draw

import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Color
import org.jetbrains.skia.Surface
import top.colter.dynamic.agent.config.ImageConfig
import top.colter.dynamic.agent.dota2.ANONYMOUS_PLAYER_NAME
import top.colter.dynamic.agent.dota2.Dota2MatchReport
import top.colter.dynamic.agent.dota2.Dota2PlayerCard
import java.awt.Rectangle
import java.awt.image.BufferedImage
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class Dota2ReportAvatarDrawTest {
    @Test fun `Steam avatar matches the main equipment width on both report cards`() = runBlocking<Unit> {
        val player = Dota2PlayerCard("A long display name with 中文", "影魔", rankName = "超凡入圣", isMvp = true)
        val anonymous = Dota2PlayerCard(ANONYMOUS_PLAYER_NAME, "莱恩", isRadiant = false, isSvp = true)
        val report = Dota2MatchReport(
            radiantWin = true,
            players = listOf(player, anonymous),
            mvpReason = "A short player review.", svpReason = "Another short player review.",
            radiantMvpReason = "A short player review.", direMvpReason = "Another short player review.",
        )
        val avatarColor = Color.MAGENTA
        Surface.makeRasterN32Premul(32, 32).use { surface ->
            surface.canvas.clear(avatarColor)
            surface.makeImageSnapshot().use { avatar ->
                for (full in listOf(false, true)) {
                    val withoutAvatar = render(report, full)
                    val withAvatar = render(report.copy(players = listOf(player.copy(steamAvatar = avatar), anonymous)), full)
                    assertEquals(withoutAvatar.width, withAvatar.width)
                    assertEquals(withoutAvatar.height, withAvatar.height)

                    val contentMiddle = withAvatar.height / 2
                    val avatarWidth = 50
                    val statsBounds = Rectangle(inset.toInt() + 156, 152 + 60 + 35, avatarWidth, avatarWidth)
                    val reviewBounds = Rectangle(inset.toInt() + 9 + 270, 152 + 2 * 60 + 2 * (394 + 12) + 56 + 9 + 6, avatarWidth, avatarWidth)
                    assertEquals(statsBounds, withAvatar.colorBounds(avatarColor, 0 until contentMiddle))
                    assertEquals(reviewBounds, withAvatar.colorBounds(avatarColor, contentMiddle until withAvatar.height))
                    assertNull(withoutAvatar.colorBounds(avatarColor, 0 until withoutAvatar.height))
                }
            }
        }
    }

    private fun BufferedImage.colorBounds(color: Int, rows: IntRange): Rectangle? {
        var bounds: Rectangle? = null
        for (y in rows) {
            for (x in 0 until width) {
                if (getRGB(x, y) != color) continue
                val pixel = Rectangle(x, y, 1, 1)
                if (bounds == null) bounds = pixel else bounds.add(pixel)
            }
        }
        return bounds
    }

    private suspend fun render(report: Dota2MatchReport, full: Boolean): BufferedImage {
        val config = ImageConfig(factor = 1f)
        val image = if (full) dota2FullAnalyzeDraw(report, config) else dota2MatchDraw(report, config)
        return assertNotNull(image).use { picture ->
            assertNotNull(picture.encodeToData()).use { ImageIO.read(it.bytes.inputStream()) }
        }
    }
}
