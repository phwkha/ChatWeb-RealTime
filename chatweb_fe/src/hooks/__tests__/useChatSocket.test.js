import { act, renderHook } from '@testing-library/react'
import { describe, it, expect, vi, beforeEach } from 'vitest'
import { useChatSocket } from '../useChatSocket.js'

let mockActivate = vi.fn()
let mockDeactivate = vi.fn()
let mockPublish = vi.fn()
let mockSubscribe = vi.fn()
let capturedOptions = null
let currentClient = null

vi.mock('@stomp/stompjs', () => ({
  Client: class {
    constructor(options) {
      capturedOptions = options
      currentClient = this
      this.connected = false
      this.activate = mockActivate
      this.deactivate = mockDeactivate
      this.publish = mockPublish
      this.subscribe = mockSubscribe
    }
  },
}))

vi.mock('sockjs-client', () => ({
  default: vi.fn(),
}))

vi.mock('../../services/apiClient.js', () => ({
  API_BASE_URL: 'http://localhost:8080',
  getAccessToken: vi.fn(() => 'mock-jwt-token'),
  refreshAccessToken: vi.fn(async () => {}),
}))

describe('useChatSocket', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    capturedOptions = null
    currentClient = null
  })

  it('does not initialize client when disabled', () => {
    const { result } = renderHook(() =>
      useChatSocket({ enabled: false, language: 'vi' })
    )
    expect(mockActivate).not.toHaveBeenCalled()
    expect(result.current.connectionState).toBe('connecting')
  })

  it('initializes and activates client with Authorization header when enabled', () => {
    const onConnected = vi.fn()
    renderHook(() =>
      useChatSocket({ enabled: true, language: 'vi', onConnected })
    )

    expect(mockActivate).toHaveBeenCalledTimes(1)
    expect(capturedOptions).toBeDefined()
    expect(capturedOptions.connectHeaders).toEqual({
      'Accept-Language': 'vi',
      Authorization: 'Bearer mock-jwt-token',
    })
  })

  it('deactivates client on unmount', () => {
    const { unmount } = renderHook(() =>
      useChatSocket({ enabled: true, language: 'vi' })
    )

    unmount()
    expect(mockDeactivate).toHaveBeenCalledTimes(1)
  })

  it.each([
    ['sendEditMessage', '/app/chat/editMessage', { messageId: 'm-1', recipient: 'bob', newContent: 'edited' }],
    ['sendRevokeMessage', '/app/chat/revokeMessage', { messageId: 'm-1', recipient: 'bob' }],
    ['sendReaction', '/app/chat/reactToMessage', { messageId: 'm-1', recipient: 'bob', reactionType: null }],
  ])('%s publishes its own DTO only when connected', (method, destination, request) => {
    const { result } = renderHook(() => useChatSocket({ enabled: true, language: 'vi' }))
    expect(result.current[method](request)).toBe(false)
    expect(mockPublish).not.toHaveBeenCalled()
    act(() => {
      currentClient.connected = true
      capturedOptions.onConnect()
    })
    expect(result.current[method](request)).toBe(true)
    expect(mockPublish).toHaveBeenCalledWith({ destination, body: JSON.stringify(request) })
  })

  it('delivers message updates and request-scoped errors to their respective callbacks', () => {
    const onNotification = vi.fn()
    const onError = vi.fn()
    renderHook(() => useChatSocket({ enabled: true, language: 'vi', onNotification, onError }))
    act(() => capturedOptions.onConnect())
    const subscriptions = Object.fromEntries(mockSubscribe.mock.calls)
    const update = { type: 'EDIT_MESSAGE', relatedUsername: 'alice', data: { id: 'm-1', content: 'edited' } }
    const error = { code: 403, errorCode: 'ACCESS_FORBIDDEN', request: { messageId: 'm-1', recipient: 'bob' } }
    subscriptions['/user/queue/notifications']({ body: JSON.stringify(update) })
    subscriptions['/user/queue/errors']({ body: JSON.stringify(error) })
    expect(onNotification).toHaveBeenCalledWith(update)
    expect(onError).toHaveBeenCalledWith(error)
  })

  it('exposes a reconnecting transport when connection options change', async () => {
    const { result, rerender } = renderHook((options) => useChatSocket(options), {
      initialProps: { enabled: true, language: 'vi' },
    })
    act(() => {
      currentClient.connected = true
      capturedOptions.onConnect()
    })
    expect(result.current.connectionState).toBe('connected')
    rerender({ enabled: true, language: 'en' })
    await act(async () => capturedOptions.beforeConnect())
    expect(result.current.connectionState).toBe('connecting')
    expect(result.current.sendRevokeMessage({ messageId: 'm-1', recipient: 'bob' })).toBe(false)
    expect(mockPublish).not.toHaveBeenCalled()
  })
})
