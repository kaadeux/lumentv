package com.lumentv.desktop

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import uk.co.caprica.vlcj.player.component.EmbeddedMediaPlayerComponent
import java.awt.Color
import java.awt.MouseInfo
import java.awt.Robot
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.JFrame
import javax.swing.JWindow
import javax.swing.SwingUtilities

/**
 * Dev only (OVERLAY_FOCUS=1, moves the mouse for a few seconds): another window is the active one, the mouse comes back
 * over the player: the controls' window is still there and the player sees the mouse. Nothing is played.
 */
class OverlayFocusTest {
    @Test fun controlsStayWhenAnotherWindowIsActive() {
        assumeTrue(System.getenv("OVERLAY_FOCUS") == "1")
        assertEquals("vlcj alone", false, run(keep = false).first)
        val (shown, moves) = run(keep = true)
        assertEquals("with keepOverlay", true, shown)
        assertEquals("mouse seen over the picture", true, moves > 0)
    }

    /** The controls' window still shown, and the mouse moves the picture received. */
    private fun run(keep: Boolean): Pair<Boolean, Int> {
        val moves = AtomicInteger()
        lateinit var frame: JFrame; lateinit var other: JFrame; lateinit var overlay: JWindow; lateinit var c: EmbeddedMediaPlayerComponent
        val before = MouseInfo.getPointerInfo().location
        SwingUtilities.invokeAndWait {
            frame = JFrame("Test lecteur"); c = EmbeddedMediaPlayerComponent(Vlc.factory, null, null, null, null)
            frame.add(c); frame.setBounds(100, 100, 600, 400); frame.isAlwaysOnTop = true; frame.isVisible = true
            overlay = JWindow(frame).apply { background = Color(0, 0, 0, 0) }
            c.videoSurfaceComponent().addMouseMotionListener(object : MouseAdapter() { override fun mouseMoved(e: MouseEvent) { moves.incrementAndGet() } })
            c.mediaPlayer().overlay().set(overlay)
            if (keep) PlayerWindow.keepOverlay(frame)
            c.mediaPlayer().overlay().enable(true)
            other = JFrame("Autre fenêtre").apply { setBounds(750, 100, 300, 200); isAlwaysOnTop = true; isVisible = true }
        }
        Thread.sleep(700)
        val robot = Robot()
        // A real click: Windows gives the focus to the other window.
        robot.mouseMove(900, 115); robot.mousePress(MouseEvent.BUTTON1_DOWN_MASK); robot.mouseRelease(MouseEvent.BUTTON1_DOWN_MASK)
        Thread.sleep(700)
        println("keep=$keep active: lecteur=${frame.isActive} autre=${other.isActive}")
        moves.set(0)
        repeat(10) { robot.mouseMove(300 + it * 10, 300); Thread.sleep(40) }
        Thread.sleep(200)
        val shown = overlay.isVisible
        robot.mouseMove(before.x, before.y)
        SwingUtilities.invokeAndWait { other.dispose(); overlay.dispose(); frame.dispose(); c.release() }
        println("keep=$keep commandes=$shown souris=${moves.get()}")
        return shown to moves.get()
    }
}
