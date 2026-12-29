package org.stypox.dicio.di

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.delay

class WakeMicCoordinatorTest : StringSpec({
    "wake mic acquisition succeeds when not paused and fails when paused" {
        val coordinator = WakeMicCoordinator()

        coordinator.tryAcquireWakeMic().shouldBeTrue()
        coordinator.wakeHoldingMic.value.shouldBeTrue()

        coordinator.releaseWakeMic()
        coordinator.wakeHoldingMic.value.shouldBeFalse()

        coordinator.setSttPaused(true).shouldBeFalse()
        coordinator.pauseRequested.value.shouldBeTrue()
        coordinator.tryAcquireWakeMic().shouldBeFalse()
        coordinator.wakeHoldingMic.value.shouldBeFalse()

        coordinator.setSttPaused(false).shouldBeFalse()
        coordinator.tryAcquireWakeMic().shouldBeTrue()
    }

    "setSttPaused reports when wake mic is held and awaitWakeMicReleased unblocks on release" {
        val coordinator = WakeMicCoordinator()
        coordinator.tryAcquireWakeMic().shouldBeTrue()

        // Requesting pause while wake holds mic returns true
        coordinator.setSttPaused(true).shouldBeTrue()
        coordinator.pauseRequested.value.shouldBeTrue()

        val waiter = async {
            coordinator.awaitWakeMicReleased(timeoutMillis = 1000L)
        }

        delay(30)
        waiter.isCompleted.shouldBeFalse()

        coordinator.releaseWakeMic()
        waiter.await().shouldBeTrue()
        coordinator.tryAcquireWakeMic().shouldBeFalse()

        coordinator.setSttPaused(false).shouldBeFalse()
        coordinator.tryAcquireWakeMic().shouldBeTrue()
    }

    "awaitWakeMicReleased returns false on timeout without deadlocking" {
        val coordinator = WakeMicCoordinator()
        coordinator.tryAcquireWakeMic().shouldBeTrue()
        coordinator.setSttPaused(true).shouldBeTrue()

        coordinator.awaitWakeMicReleased(timeoutMillis = 50L).shouldBeFalse()
    }
})
