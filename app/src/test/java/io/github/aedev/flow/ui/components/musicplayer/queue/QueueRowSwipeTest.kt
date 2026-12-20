package io.github.aedev.flow.ui.components.musicplayer.queue

import com.google.common.truth.Truth.assertThat
import io.github.aedev.flow.data.local.QueueSwipeAction
import org.junit.Test

class QueueRowSwipeTest {
    @Test
    fun `a radio suggestion follows the queue swipe settings`() {
        assertThat(QueueSwipeAction.BLOCK_ARTIST.radioSwipe).isEqualTo(QueueRowSwipe.BLOCK_ARTIST)
        assertThat(QueueSwipeAction.BLOCK_TRACK.radioSwipe).isEqualTo(QueueRowSwipe.BLOCK_TRACK)
        assertThat(QueueSwipeAction.PLAY_NEXT.radioSwipe).isEqualTo(QueueRowSwipe.PLAY_NEXT)
        assertThat(QueueSwipeAction.REMOVE.radioSwipe).isEqualTo(QueueRowSwipe.REMOVE)
    }

    @Test
    fun `moving to the end of the queue adds a radio suggestion to its end`() {
        assertThat(QueueSwipeAction.MOVE_TO_END.radioSwipe).isEqualTo(QueueRowSwipe.ADD_TO_QUEUE)
    }

    @Test
    fun `the default swipes block the artist to the left and the song to the right`() {
        val swipes = QueueSwipes()
        assertThat(swipes.left.radioSwipe).isEqualTo(QueueRowSwipe.BLOCK_ARTIST)
        assertThat(swipes.right.radioSwipe).isEqualTo(QueueRowSwipe.BLOCK_TRACK)
        assertThat(swipes.left.rowSwipe).isEqualTo(QueueRowSwipe.BLOCK_ARTIST)
        assertThat(swipes.right.rowSwipe).isEqualTo(QueueRowSwipe.BLOCK_TRACK)
    }
}
