import { act, renderHook } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { MESSAGE_ACTION_TIMEOUT_MS, useMessageActions } from '../useMessageActions.js'

const t = (key) => key
const cases = [
  ['editMessage', 'sendEditMessage', 'EDIT_MESSAGE', { newContent: 'edited' }, { content: 'edited' }],
  ['revokeMessage', 'sendRevokeMessage', 'REVOKE_MESSAGE', {}, { deleted: true }],
  ['reactToMessage', 'sendReaction', 'REACT_MESSAGE', { reactionType: 'HEART' }, { reactions: { alice: 'HEART' } }],
]
const request = (extra = {}) => ({ messageId: 'message-1', recipient: 'bob', ...extra })
const notification = (type, data = {}, actor = 'alice') => ({
  type, relatedUsername: actor, message: 'accepted',
  data: { id: 'message-1', sender: 'alice', recipient: 'bob', ...data },
})
const observe = (promise) => {
  const success = vi.fn()
  const failure = vi.fn()
  promise.then(success, failure)
  return { success, failure }
}
const setup = (overrides = {}) => {
  const props = {
    username: 'alice', connectionState: 'connected', t,
    sendEditMessage: vi.fn(() => true), sendRevokeMessage: vi.fn(() => true), sendReaction: vi.fn(() => true),
    ...overrides,
  }
  return { ...renderHook((options) => useMessageActions(options), { initialProps: props }), props }
}

describe('useMessageActions', () => {
  beforeEach(() => vi.useFakeTimers())
  afterEach(() => vi.useRealTimers())

  it.each(cases)('%s waits for the actor update from the consumer', async (method, sender, type, body, data) => {
    const { result, props } = setup()
    const command = request(body)
    const completion = observe(result.current[method](command))
    expect(props[sender]).toHaveBeenCalledWith(command)
    expect(completion.success).not.toHaveBeenCalled()
    await act(async () => result.current.handleNotification(notification(type, data)))
    expect(completion.success).toHaveBeenCalledWith({ data: notification(type, data).data, message: 'accepted' })
    expect(completion.failure).not.toHaveBeenCalled()
    expect(vi.getTimerCount()).toBe(0)
  })

  it('does not confirm a request using another participant, message, or edited value', async () => {
    const { result } = setup()
    const completion = observe(result.current.editMessage(request({ newContent: 'edited' })))
    for (const update of [
      notification('EDIT_MESSAGE', { content: 'edited' }, 'bob'),
      notification('EDIT_MESSAGE', { id: 'message-2', content: 'edited' }),
      notification('EDIT_MESSAGE', { content: 'another tab' }),
    ]) expect(result.current.handleNotification(update)).toBe(false)
    expect(completion.success).not.toHaveBeenCalled()
    await act(async () => result.current.handleNotification(notification('EDIT_MESSAGE', { content: 'edited' })))
    expect(completion.success).toHaveBeenCalledOnce()
  })

  it('confirms removal of only the current user reaction', async () => {
    const { result } = setup()
    const completion = observe(result.current.reactToMessage(request({ reactionType: null })))
    expect(result.current.handleNotification(notification('REACT_MESSAGE', { reactions: { alice: 'HEART' } }))).toBe(false)
    await act(async () => result.current.handleNotification(notification('REACT_MESSAGE', { reactions: { bob: 'LIKE' } })))
    expect(completion.success).toHaveBeenCalledOnce()
  })

  it('correlates a masked edit and ignores responses from a different edit', async () => {
    const { result } = setup()
    const command = request({ newContent: 'edited', requestId: 'edit-1' })
    const completion = observe(result.current.editMessage(command))
    const masked = notification('EDIT_MESSAGE', { content: 'e****d' })

    expect(result.current.handleNotification({ ...masked, requestId: 'edit-2' })).toBe(false)
    expect(result.current.handleError({ request: { ...command, requestId: 'edit-2' } })).toBe(false)
    await act(async () => result.current.handleNotification({ ...masked, requestId: 'edit-1' }))

    expect(completion.success).toHaveBeenCalledWith({ data: masked.data, message: 'accepted' })
    expect(completion.failure).not.toHaveBeenCalled()
  })

  it('does not overwrite a pending change on the same message', async () => {
    const { result, props } = setup()
    const first = observe(result.current.editMessage(request({ newContent: 'edited' })))
    const duplicate = observe(result.current.revokeMessage(request()))
    await act(async () => {})
    expect(duplicate.failure).toHaveBeenCalledWith(expect.objectContaining({ message: 'messageActionInProgress' }))
    expect(props.sendRevokeMessage).not.toHaveBeenCalled()
    await act(async () => result.current.handleNotification(notification('EDIT_MESSAGE', { content: 'edited' })))
    expect(first.success).toHaveBeenCalledOnce()
  })

  it.each(cases)('%s rejects a matching server error and leaves other requests pending', async (method, _sender, type, body, data) => {
    const { result } = setup()
    const command = request(body)
    const first = observe(result.current[method](command))
    const second = observe(result.current.editMessage(request({ messageId: 'message-2', newContent: 'second' })))
    const error = { errorCode: 'ACCESS_FORBIDDEN', message: 'Forbidden', request: command }
    await act(async () => result.current.handleError(error))
    expect(first.failure).toHaveBeenCalledWith(error)
    expect(second.failure).not.toHaveBeenCalled()
    expect(result.current.handleNotification(notification(type, data))).toBe(false)
    await act(async () => result.current.handleNotification(notification('EDIT_MESSAGE', { id: 'message-2', content: 'second' })))
    expect(second.success).toHaveBeenCalledOnce()
  })

  it('accepts a removal error when the server omits the null reactionType field', async () => {
    const { result } = setup()
    const completion = observe(result.current.reactToMessage(request({ reactionType: null })))
    const error = { errorCode: 'SYSTEM_OVERLOAD', message: 'Failed', request: request() }
    await act(async () => result.current.handleError(error))
    expect(completion.failure).toHaveBeenCalledWith(error)
  })

  it('ignores errors that refer to another edit or an outgoing new message', async () => {
    const { result } = setup()
    const completion = observe(result.current.editMessage(request({ newContent: 'edited' })))
    expect(result.current.handleError({ request: request({ newContent: 'previous' }) })).toBe(false)
    expect(result.current.handleError({ request: { localId: 'local-1', recipient: 'bob' } })).toBe(false)
    await act(async () => result.current.handleNotification(notification('EDIT_MESSAGE', { content: 'edited' })))
    expect(completion.failure).not.toHaveBeenCalled()
    expect(completion.success).toHaveBeenCalledOnce()
  })

  it('reconciles unscoped errors without assigning them to a random message', async () => {
    const { result } = setup()
    const first = observe(result.current.editMessage(request({ newContent: 'edited' })))
    const second = observe(result.current.revokeMessage(request({ messageId: 'message-2' })))
    await act(async () => result.current.handleError({ errorCode: 'RATE_LIMITED', message: 'Slow down' }))
    expect(first.failure).toHaveBeenCalledWith(expect.objectContaining({ unconfirmed: true, silent: false, message: 'Slow down' }))
    expect(second.failure).toHaveBeenCalledWith(expect.objectContaining({ unconfirmed: true, silent: true }))
    expect(vi.getTimerCount()).toBe(0)
  })

  it('times out without claiming that Kafka rejected the operation', async () => {
    const { result } = setup()
    const completion = observe(result.current.editMessage(request({ newContent: 'edited' })))
    await act(async () => vi.advanceTimersByTime(MESSAGE_ACTION_TIMEOUT_MS))
    expect(completion.failure).toHaveBeenCalledWith(expect.objectContaining({ unconfirmed: true, message: 'messageActionUnconfirmed' }))
    expect(result.current.handleNotification(notification('EDIT_MESSAGE', { content: 'edited' }))).toBe(false)
  })

  it('refuses disconnected sends and immediately clears failed local publications', async () => {
    const { result, props, rerender } = setup({ connectionState: 'reconnecting' })
    const disconnected = observe(result.current.revokeMessage(request()))
    await act(async () => {})
    expect(disconnected.failure).toHaveBeenCalledWith(expect.objectContaining({ message: 'socketError' }))
    expect(props.sendRevokeMessage).not.toHaveBeenCalled()
    rerender({ ...props, connectionState: 'connected', sendRevokeMessage: () => false })
    const refused = observe(result.current.revokeMessage(request()))
    await act(async () => {})
    expect(refused.failure).toHaveBeenCalledWith(expect.objectContaining({ message: 'socketError' }))
    expect(vi.getTimerCount()).toBe(0)
  })

  it('treats socket exceptions as unconfirmed and clears their timers', async () => {
    const { result } = setup({ sendEditMessage: () => { throw new Error('Connection lost') } })
    const completion = observe(result.current.editMessage(request({ newContent: 'edited' })))
    await act(async () => {})
    expect(completion.failure).toHaveBeenCalledWith(expect.objectContaining({ unconfirmed: true }))
    expect(vi.getTimerCount()).toBe(0)
  })

  it('releases pending UI after a disconnect without replaying the command', async () => {
    const { result, props, rerender } = setup()
    const completion = observe(result.current.revokeMessage(request()))
    await act(async () => rerender({ ...props, connectionState: 'reconnecting' }))
    expect(completion.failure).toHaveBeenCalledWith(expect.objectContaining({ unconfirmed: true }))
    rerender(props)
    expect(props.sendRevokeMessage).toHaveBeenCalledOnce()
    expect(vi.getTimerCount()).toBe(0)
  })

  it('cancels pending actions silently when the account changes or the component unmounts', async () => {
    const { result, props, rerender, unmount } = setup()
    const first = observe(result.current.revokeMessage(request()))
    await act(async () => rerender({ ...props, username: 'other' }))
    expect(first.failure).toHaveBeenCalledWith(expect.objectContaining({ cancelled: true, silent: true }))
    const second = observe(result.current.revokeMessage(request()))
    await act(async () => unmount())
    expect(second.failure).toHaveBeenCalledWith(expect.objectContaining({ cancelled: true, silent: true }))
    expect(vi.getTimerCount()).toBe(0)
  })
})
