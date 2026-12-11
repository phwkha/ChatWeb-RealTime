import '@testing-library/jest-dom/vitest'
import { afterEach, vi } from 'vitest'

afterEach(() => {
  vi.useRealTimers()
  vi.clearAllTimers()
})

// Mock BroadcastChannel
if (typeof globalThis.BroadcastChannel === 'undefined') {
  globalThis.BroadcastChannel = class {
    constructor(name) {
      this.name = name
      this.onmessage = null
    }
    postMessage() {}
    close() {}
  }
}

// Mock window.scrollTo and Element.scrollIntoView
if (typeof window !== 'undefined') {
  window.scrollTo = () => {}
  window.Element.prototype.scrollTo = () => {}
  window.Element.prototype.scrollIntoView = () => {}

  if (!window.HTMLDialogElement.prototype.showModal) {
    window.HTMLDialogElement.prototype.showModal = function () { this.open = true }
    window.HTMLDialogElement.prototype.close = function () { this.open = false }
  }
}

// Mock HTMLAudioElement play/pause
if (typeof window !== 'undefined' && window.Audio) {
  window.Audio.prototype.play = () => Promise.resolve()
  window.Audio.prototype.pause = () => {}
}
