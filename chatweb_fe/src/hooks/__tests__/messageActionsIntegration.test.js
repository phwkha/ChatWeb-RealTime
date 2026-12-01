import { act, renderHook, waitFor } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { useChatRealtime } from '../useChatRealtime.js'
import { useConversationMessages } from '../useConversationMessages.js'
import { useNotifications } from '../useNotifications.js'
import { apiRequest } from '../../services/apiClient.js'

vi.mock('../../services/apiClient.js', async () => ({
  ...await vi.importActual('../../services/apiClient.js'), apiRequest: vi.fn(),
}))

const sends = {
  sendPrivateMessage: vi.fn(() => true), sendWorldMessage: vi.fn(() => true), sendWorldChat: vi.fn(() => true),
  sendEditMessage: vi.fn(() => true), sendRevokeMessage: vi.fn(() => true), sendReaction: vi.fn(() => true),
}
let callbacks
vi.mock('../useChatSocket.js', () => ({
  useChatSocket: (options) => {
    callbacks = options
    return { connectionState: 'connected', ...sends }
  },
}))

const alice = { username: 'alice' }
const bob = { username: 'bob' }
const t = (key) => key
const showToast = vi.fn()
const inboxSound = vi.fn()
const notificationSound = vi.fn()
const original = {
  id: 'message-1', sender: 'alice', recipient: 'bob', content: 'original',
  messageType: 'CHAT', contentType: 'TEXT', timestamp: '2026-09-19T10:00:00Z',
  reactions: { bob: 'LIKE' }, fileUrl: null, status: 'SENT',
}
const older = {
  ...original, id: 'older', sender: 'bob', recipient: 'alice', content: 'quoted original',
  fileUrl: 'https://example.com/image.png', fileName: 'image.png', fileSize: 100,
}
let history

function useHarness({ selectedUser = bob } = {}) {
  const notifications = useNotifications({
    enabled: true, currentUser: alice, activeSection: 'chat', playNotificationSound: notificationSound, showToast, t,
  })
  const realtime = useChatRealtime({
    currentUser: alice, selectedUser, activeSection: 'chat', blockedMessageIntervals: {}, language: 'en',
    playNotificationSound: notificationSound, playInboxSound: inboxSound, showToast, t,
    setMessagesByUser: (update) => messages.setMessagesByUser(update),
    messagesByUserRef: { get current() { return messages.messagesByUser } },
    recordMessageEdit: (...args) => messages.recordMessageEdit(...args),
    updateReplyMessageCache: (...args) => messages.updateReplyMessageCache(...args),
    removeRateLimitedMessage: (...args) => messages.removeRateLimitedMessage(...args),
    loadConversation: (...args) => messages.loadConversation(...args),
    scheduleConnectionSync: () => {}, updatePeerPresence: () => {},
    onRealtimeNotification: notifications.handleRealtimeNotification,
  })
  const messages = useConversationMessages({
    user: alice, selectedUser, activeSection: 'chat', connectionState: realtime.connectionState,
    blockedMessageIntervals: {}, sendPrivateMessage: realtime.sendPrivateMessage, sendTypingStatus: realtime.sendTypingStatus,
    editMessage: realtime.editMessage, revokeMessage: realtime.revokeMessage, reactToMessage: realtime.reactToMessage,
    showToast, t, selectedUserIsTyping: false,
  })
  return { ...messages, unreadCounts: realtime.unreadCounts, notifications: notifications.notifications, notificationCount: notifications.unreadCount }
}

const update = (type, data, actor = 'alice') => ({ type, relatedUsername: actor, message: 'accepted', data })
const currentMessage = (result) => result.current.messagesByUser.bob.find((message) => message.id === 'message-1')
const assertNoMutationHttp = () => expect(apiRequest.mock.calls.some(([url]) => /messages\/(edit|revoke|reaction)/.test(url))).toBe(false)

describe('message mutation WebSocket integration', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    localStorage.clear()
    for (const send of Object.values(sends)) send.mockReset().mockReturnValue(true)
    history = [{ ...original, reactions: { ...original.reactions } }]
    vi.mocked(apiRequest).mockImplementation(async (url) => {
      if (url.includes('/api/messages/private')) return { data: { content: history, hasMore: false, nextCursor: null } }
      if (url === '/api/messages/unread-counts') return { data: { unreadCounts: {} } }
      if (url === '/api/notifications/unread-counts') return { data: 0 }
      if (url === '/api/messages/message-1') return { data: history.find((message) => message.id === 'message-1') }
      if (url === '/api/messages/older') return { data: older }
      return { data: { content: [] } }
    })
  })

  it.each(['EDIT', 'REVOKE', 'REACT'])('%s publishes its DTO and completes on the consumer update', async (action) => {
    const { result } = renderHook(() => useHarness())
    await waitFor(() => expect(result.current.messagesByUser.bob).toHaveLength(1))
    const message = currentMessage(result)
    let operation
    let expected
    let type
    let requestId
    if (action === 'EDIT') {
      act(() => result.current.beginMessageEdit(message))
      act(() => result.current.setEditingMessageContent('edited'))
      act(() => { operation = result.current.saveMessageEdit(message) })
      expect(sends.sendEditMessage).toHaveBeenCalledWith({
        messageId: 'message-1', recipient: 'bob', newContent: 'edited', requestId: expect.any(String),
      })
      requestId = sends.sendEditMessage.mock.calls[0][0].requestId
      expected = { ...original, content: 'e****d', edited: true }
      type = 'EDIT_MESSAGE'
    } else if (action === 'REVOKE') {
      act(() => result.current.setRevokeTargetMessage(message))
      act(() => { operation = result.current.revokeChatMessage() })
      expect(sends.sendRevokeMessage).toHaveBeenCalledWith({ messageId: 'message-1', recipient: 'bob' })
      expected = { ...original, deleted: true, content: '', reactions: null }
      type = 'REVOKE_MESSAGE'
    } else {
      act(() => { operation = result.current.toggleReaction(message, 'HEART') })
      expect(sends.sendReaction).toHaveBeenCalledWith({ messageId: 'message-1', recipient: 'bob', reactionType: 'HEART' })
      expect(currentMessage(result).reactions.alice).toBe('HEART')
      expected = { ...original, reacted: true, reactions: { alice: 'HEART', bob: 'LIKE' } }
      type = 'REACT_MESSAGE'
    }
    expect(showToast).not.toHaveBeenCalled()
    if (action === 'REACT') expect(result.current.reactionSubmittingId).toBe('message-1')
    else expect(result.current.messageActionPending).toBe(true)

    await act(async () => {
      await callbacks.onNotification({ ...update(type, expected), requestId })
      await operation
    })

    expect(currentMessage(result)).toMatchObject(expected)
    expect(result.current.messageActionPending).toBe(false)
    expect(result.current.reactionSubmittingId).toBeNull()
    if (action === 'EDIT') expect(result.current.editingMessageId).toBeNull()
    if (action === 'REVOKE') expect(result.current.revokeTargetMessage).toBeNull()
    expect(result.current.notifications).toEqual([])
    expect(result.current.notificationCount).toBe(0)
    expect(result.current.unreadCounts).toEqual({})
    expect(inboxSound).not.toHaveBeenCalled()
    expect(notificationSound).not.toHaveBeenCalled()
    assertNoMutationHttp()
  })

  it('sends null when removing the current user reaction while preserving other users', async () => {
    history = [{ ...original, reactions: { alice: 'HEART', bob: 'LIKE' } }]
    const { result } = renderHook(() => useHarness())
    await waitFor(() => expect(result.current.messagesByUser.bob).toHaveLength(1))
    let operation
    act(() => { operation = result.current.toggleReaction(currentMessage(result), 'HEART') })
    expect(sends.sendReaction).toHaveBeenCalledWith({ messageId: 'message-1', recipient: 'bob', reactionType: null })
    expect(currentMessage(result).reactions).toEqual({ bob: 'LIKE' })
    await act(async () => {
      await callbacks.onNotification(update('REACT_MESSAGE', { ...original, reactions: { bob: 'LIKE' }, reacted: true }))
      await operation
    })
    expect(currentMessage(result).reactions).toEqual({ bob: 'LIKE' })
    assertNoMutationHttp()
  })

  it.each(['EDIT', 'REACT'])('does not reapply the %s confirmation over a newer consumer update', async (action) => {
    const { result } = renderHook(() => useHarness())
    await waitFor(() => expect(result.current.messagesByUser.bob).toHaveLength(1))
    let operation
    let confirmed
    if (action === 'EDIT') {
      act(() => result.current.beginMessageEdit(currentMessage(result)))
      act(() => result.current.setEditingMessageContent('edited'))
      act(() => { operation = result.current.saveMessageEdit(currentMessage(result)) })
      confirmed = { ...original, content: 'edited', edited: true }
    } else {
      act(() => { operation = result.current.toggleReaction(currentMessage(result), 'HEART') })
      confirmed = { ...original, reactions: { alice: 'HEART', bob: 'LIKE' } }
    }
    const newer = { ...confirmed, reactions: { ...confirmed.reactions, bob: 'LAUGH' } }
    await act(async () => {
      // Multiple STOMP frames can be dispatched before the awaiting UI resumes.
      callbacks.onNotification(update(`${action}_MESSAGE`, confirmed))
      callbacks.onNotification(update('REACT_MESSAGE', newer, 'bob'))
      await operation
    })
    expect(currentMessage(result).reactions.bob).toBe('LAUGH')
  })

  it('leaves the editor draft open after a request-scoped error and reports the error once', async () => {
    const { result } = renderHook(() => useHarness())
    await waitFor(() => expect(result.current.messagesByUser.bob).toHaveLength(1))
    act(() => result.current.beginMessageEdit(currentMessage(result)))
    act(() => result.current.setEditingMessageContent('edited'))
    let operation
    act(() => { operation = result.current.saveMessageEdit(currentMessage(result)) })
    await act(async () => {
      callbacks.onError({ errorCode: 'ACCESS_FORBIDDEN', message: 'You cannot edit this message.', request: {
        messageId: 'message-1', recipient: 'bob', newContent: 'edited',
      } })
      await operation
    })
    expect(currentMessage(result).content).toBe('original')
    expect(result.current.editingMessageId).toBe('message-1')
    expect(result.current.editingMessageContent).toBe('edited')
    expect(result.current.messageActionPending).toBe(false)
    expect(showToast).toHaveBeenCalledExactlyOnceWith('You cannot edit this message.', 'error')
  })

  it('rolls back only the failed user reaction without losing newer edits or other reactions', async () => {
    const { result } = renderHook(() => useHarness())
    await waitFor(() => expect(result.current.messagesByUser.bob).toHaveLength(1))
    let operation
    act(() => { operation = result.current.toggleReaction(currentMessage(result), 'HEART') })
    await act(async () => {
      await callbacks.onNotification(update('EDIT_MESSAGE', { ...original, content: 'newer edit' }))
      await callbacks.onNotification(update('REACT_MESSAGE', {
        ...original, content: 'newer edit', reactions: { alice: 'HEART', bob: 'LAUGH' },
      }, 'bob'))
    })
    expect(result.current.reactionSubmittingId).toBe('message-1')
    await act(async () => {
      callbacks.onError({ errorCode: 'SYSTEM_OVERLOAD', message: 'Publish failed', request: {
        messageId: 'message-1', recipient: 'bob', reactionType: 'HEART',
      } })
      await operation
    })
    expect(currentMessage(result).content).toBe('newer edit')
    expect(currentMessage(result).reactions).toEqual({ bob: 'LAUGH' })
    expect(showToast).toHaveBeenCalledExactlyOnceWith('Publish failed', 'error')
  })

  it('reconciles unscoped rate errors without deleting an unrelated outgoing chat message', async () => {
    const { result } = renderHook(() => useHarness())
    await waitFor(() => expect(result.current.messagesByUser.bob).toHaveLength(1))
    act(() => result.current.setMessageDraft('new outgoing message'))
    await act(async () => result.current.submitMessage({ preventDefault() {} }))
    const localId = result.current.messagesByUser.bob.find((message) => message.content === 'new outgoing message').localId
    let operation
    act(() => { operation = result.current.toggleReaction(currentMessage(result), 'HEART') })
    await act(async () => {
      callbacks.onError({ errorCode: 'RATE_LIMITED', message: 'Slow down' })
      await operation
    })
    await waitFor(() => expect(apiRequest).toHaveBeenCalledWith('/api/messages/message-1'))
    expect(currentMessage(result).reactions).toEqual({ bob: 'LIKE' })
    expect(result.current.messagesByUser.bob.some((message) => message.localId === localId)).toBe(true)
    expect(result.current.rateLimitRemaining).toBe(0)
    expect(result.current.reactionSubmittingId).toBeNull()
    expect(showToast).toHaveBeenCalledExactlyOnceWith('Slow down', 'error')
    await act(async () => callbacks.onNotification(update('REACT_MESSAGE', {
      ...original, reactions: { alice: 'HEART', bob: 'LIKE' },
    })))
    expect(currentMessage(result).reactions.alice).toBe('HEART')
  })

  it('keeps a late consumer update when an unconfirmed-action read returns older data', async () => {
    let finishRead
    const defaultRequest = apiRequest.getMockImplementation()
    apiRequest.mockImplementation((url, ...args) => url === '/api/messages/message-1'
      ? new Promise((resolve) => { finishRead = resolve }) : defaultRequest(url, ...args))
    const { result } = renderHook(() => useHarness())
    await waitFor(() => expect(result.current.messagesByUser.bob).toHaveLength(1))
    let operation
    act(() => { operation = result.current.toggleReaction(currentMessage(result), 'HEART') })
    await act(async () => {
      callbacks.onError({ errorCode: 'RATE_LIMITED', message: 'Slow down' })
      await operation
    })
    await act(async () => callbacks.onNotification(update('REACT_MESSAGE', {
      ...original, reactions: { alice: 'HEART', bob: 'LIKE' },
    })))
    await act(async () => finishRead({ data: original }))
    expect(currentMessage(result).reactions.alice).toBe('HEART')
    expect(sends.sendReaction).toHaveBeenCalledOnce()
  })

  it('applies an in-flight result to its original conversation after switching contacts', async () => {
    const { result, rerender } = renderHook((props) => useHarness(props), { initialProps: { selectedUser: bob } })
    await waitFor(() => expect(result.current.messagesByUser.bob).toHaveLength(1))
    act(() => result.current.beginMessageEdit(currentMessage(result)))
    act(() => result.current.setEditingMessageContent('edited'))
    let operation
    act(() => { operation = result.current.saveMessageEdit(currentMessage(result)) })
    history = []
    rerender({ selectedUser: { username: 'charlie' } })
    await act(async () => {
      await callbacks.onNotification(update('EDIT_MESSAGE', { ...original, content: 'edited', edited: true }))
      await operation
    })
    expect(currentMessage(result).content).toBe('edited')
    expect(result.current.messagesByUser.charlie || []).toEqual([])
  })

  it('updates quoted-message cache on peer edits and clears attachments after revocation', async () => {
    const { result } = renderHook(() => useHarness())
    await waitFor(() => expect(result.current.messagesByUser.bob).toHaveLength(1))
    await act(async () => result.current.fetchReplyMessage('older'))
    expect(result.current.replyMessageCache.older.content).toBe('quoted original')
    await act(async () => callbacks.onNotification(update('EDIT_MESSAGE', { ...older, content: 'quoted edit' }, 'bob')))
    expect(result.current.replyMessageCache.older.content).toBe('quoted edit')
    await act(async () => callbacks.onNotification(update('REVOKE_MESSAGE', { ...older, deleted: true }, 'bob')))
    expect(result.current.replyMessageCache.older).toMatchObject({
      content: '', fileUrl: null, fileName: null, fileSize: null, reactions: null, deleted: true, reacted: false,
    })
    expect(inboxSound).not.toHaveBeenCalled()
    expect(result.current.unreadCounts).toEqual({})
  })
})
