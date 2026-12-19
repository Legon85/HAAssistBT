package io.homeassistant.companion.android.assist

import android.content.Context
import android.media.AudioManager
import io.homeassistant.companion.android.assist.wakeword.WakeWordListenerFactory
import io.homeassistant.companion.android.common.assist.DefaultAssistAudioStrategy
import io.homeassistant.companion.android.common.util.VoiceAudioRecorder
import io.homeassistant.companion.android.common.util.SdkVersion
import io.homeassistant.companion.android.settings.assist.AssistConfigManager
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

class AssistAudioStrategyFactoryTest {

    private lateinit var voiceAudioRecorder: VoiceAudioRecorder
    private lateinit var wakeWordListenerFactory: WakeWordListenerFactory
    private lateinit var assistConfigManager: AssistConfigManager
    private lateinit var context: Context
    private lateinit var factory: AssistAudioStrategyFactory

    @BeforeEach
    fun setUp() {
        SdkVersion.sdkInt = 31 // Android 12
        voiceAudioRecorder = mockk(relaxed = true)
        wakeWordListenerFactory = mockk(relaxed = true)
        assistConfigManager = mockk(relaxed = true)
        context = mockk(relaxed = true) {
            every { getSystemService(AudioManager::class.java) } returns mockk<AudioManager>()
        }
        factory = AssistAudioStrategyFactory(
            voiceAudioRecorder = voiceAudioRecorder,
            wakeWordListenerFactory = wakeWordListenerFactory,
            assistConfigManager = assistConfigManager,
        )
    }

    @AfterEach
    fun resetSdk() {
        SdkVersion.resetSdkInt()
    }

    @Test
    fun `Given no wake word phrase When create called Then returns DefaultAssistAudioStrategy`() {
        val strategy = factory.create(context = context, wakeWordPhrase = null)

        assertInstanceOf(DefaultAssistAudioStrategy::class.java, strategy)
    }

    @Test
    fun `Given foreground Bluetooth preference When create called Then enable playback handoff`() {
        val strategy = factory.create(context, wakeWordPhrase = null, bluetoothVoiceCommand = true)
        assertTrue(assertInstanceOf(DefaultAssistAudioStrategy::class.java, strategy).bluetoothPlaybackHandoff)
    }

    @Test
    fun `Given wake word phrase provided When create called Then returns WakeWordAssistAudioStrategy`() {
        val strategy = factory.create(context = context, wakeWordPhrase = "hey_jarvis")

        assertInstanceOf(WakeWordAssistAudioStrategy::class.java, strategy)
    }
}
