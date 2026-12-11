package com.anintellectualcompany.masterclip.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkCheckTest {
    @Test fun findsTheVideoIdInEveryKindOfYoutubeLink() {
        for (link in listOf(
            "https://youtu.be/gCNeDWCI0vo?si=x",
            "https://www.youtube.com/watch?v=gCNeDWCI0vo&t=10",
            "https://m.youtube.com/watch?feature=share&v=gCNeDWCI0vo",
            "https://youtube.com/shorts/gCNeDWCI0vo?si=abc",
            "https://www.youtube.com/live/gCNeDWCI0vo?si=1",
        )) assertEquals(link, "gCNeDWCI0vo", LinkCheck.youtubeId(link))
        assertNull(LinkCheck.youtubeId("https://www.twitch.tv/somebody"))
        assertNull(LinkCheck.youtubeId("https://www.youtube.com/@aljazeeraenglish/live"))
    }

    @Test fun readsLiveVideoAndEndedStreamPages() {
        val live = LinkCheck.parse("""<meta name="title" content="🔴 News &amp; more | Live"> "isLive":true "isLiveNow":true "lengthSeconds":"0"""")!!
        assertTrue(live.live)
        assertEquals("🔴 News & more | Live", live.title)

        val video = LinkCheck.parse("""<meta name="title" content="Squid Game &#39;Real&#39;"> "lengthSeconds":"1541" "isLiveContent":false""")!!
        assertFalse(video.live)
        assertEquals(1541, video.durationSec)
        assertEquals("Squid Game 'Real'", video.title)

        val ended = LinkCheck.parse("""<meta name="title" content="irl stream"> "isLiveContent":true "isLiveNow":false "lengthSeconds":"20394"""")!!
        assertFalse(ended.live)
        assertEquals(20394, ended.durationSec)

        val soon = LinkCheck.parse("""<meta name="title" content="Launch"> "isUpcoming":true "lengthSeconds":"0"""")!!
        assertTrue(soon.upcoming)
        assertFalse(soon.live)

        assertNull(LinkCheck.parse("<html>consent page</html>"))
    }
}
