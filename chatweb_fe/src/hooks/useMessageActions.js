import { useCallback, useEffect, useRef } from 'react'
import { getErrorMessage } from '../services/apiClient.js'

export const MESSAGE_ACTION_TIMEOUT_MS = 30000

const actionTypes = {
  EDIT_MESSAGE: 'EDIT', MESSAGE_EDITED: 'EDIT',
  REVOKE_MESSAGE: 'REVOKE', MESSAGE_REVOKED: 'REVOKE',
  REACT_MESSAGE: 'REACT', MESSAGE_REACTED: 'REACT',
}
const actionKey = (recipient, messageId) => JSON.stringify([recipient, String(messageId)])
const actionError = (message, flags = {}) => Object.assign(new Error(message), flags)

export function useMessageActions({ username, connectionState, sendEditMessage, sendRevokeMessage, sendReaction, t }) {
  const pendingRef = useRef(new Map())

  const settle = useCallback((key, error, response) => {
    const pending = pendingRef.current.get(key)
    if (!pending) return
    pendingRef.current.delete(key)
    window.clearTimeout(pending.timer)
    if (error) pending.reject(error)
    else pending.resolve(response)
  }, [])

  const rejectAll = useCallback((message, cancelled = false) => {
    let notified = false
    for (const key of pendingRef.current.keys()) {
      settle(key, actionError(message, { unconfirmed: true, cancelled, silent: cancelled || notified }))
      notified = true
    }
  }, [settle])

  useEffect(() => () => rejectAll('', true), [username, rejectAll])
  useEffect(() => {
    if (connectionState !== 'connected') rejectAll(t('messageActionUnconfirmed'))
  }, [connectionState, rejectAll, t])

  const send = useCallback((action, request, publish) => {
    if (!username || connectionState !== 'connected' || !publish) {
      return Promise.reject(actionError(t('socketError')))
    }
    const key = actionKey(request.recipient, request.messageId)
    if (pendingRef.current.has(key)) return Promise.reject(actionError(t('messageActionInProgress')))

    return new Promise((resolve, reject) => {
      const timer = window.setTimeout(() => {
        settle(key, actionError(t('messageActionUnconfirmed'), { unconfirmed: true }))
      }, MESSAGE_ACTION_TIMEOUT_MS)
      pendingRef.current.set(key, { action, request, resolve, reject, timer })
      try {
        if (!publish(request)) settle(key, actionError(t('socketError')))
      } catch (error) {
        settle(key, actionError(getErrorMessage(error, t('socketError')), { unconfirmed: true }))
      }
    })
  }, [connectionState, settle, t, username])

  const handleNotification = useCallback((notification) => {
    const action = actionTypes[notification?.type]
    const message = notification?.data
    if (!action || !message?.id || notification.relatedUsername !== username) return false
    const recipient = message.sender === username ? message.recipient : message.sender
    const key = actionKey(recipient, message.id)
    const pending = pendingRef.current.get(key)
    if (!pending || pending.action !== action) return false
    if (action === 'EDIT') {
      // Older backends confirm edits by returning the original text.
      const matchesEdit = notification.requestId
        ? notification.requestId === pending.request.requestId
        : message.content === pending.request.newContent
      if (!matchesEdit) return false
    }
    if (action === 'REACT' && (message.reactions?.[username] || null) !== pending.request.reactionType) return false
    if (action === 'REVOKE' && !(message.deleted || message.isDeleted)) return false
    settle(key, null, { data: message, message: notification.message })
    return true
  }, [settle, username])

  const handleError = useCallback((error) => {
    const request = error?.request || error?.data?.request
    if (request?.messageId && request?.recipient) {
      const key = actionKey(request.recipient, request.messageId)
      const pending = pendingRef.current.get(key)
      if (!pending) return false
      if (request.requestId && request.requestId !== pending.request.requestId) return false
      if (Object.hasOwn(request, 'newContent') && (pending.action !== 'EDIT' || request.newContent !== pending.request.newContent)) return false
      if (Object.hasOwn(request, 'reactionType') && (pending.action !== 'REACT' || request.reactionType !== pending.request.reactionType)) return false
      if (pending.action === 'EDIT' && !Object.hasOwn(request, 'newContent')) return false
      if (pending.action === 'REACT' && !Object.hasOwn(request, 'reactionType') && pending.request.reactionType !== null) return false
      settle(key, error)
      return true
    }
    if (!request && pendingRef.current.size) {
      // Some server errors (including rate limits) omit the request. Reconcile instead of guessing.
      rejectAll(getErrorMessage(error, t('messageActionUnconfirmed')))
      return true
    }
    return false
  }, [rejectAll, settle, t])

  return {
    editMessage: useCallback((request) => send('EDIT', request, sendEditMessage), [send, sendEditMessage]),
    revokeMessage: useCallback((request) => send('REVOKE', request, sendRevokeMessage), [send, sendRevokeMessage]),
    reactToMessage: useCallback((request) => send('REACT', request, sendReaction), [send, sendReaction]),
    handleNotification,
    handleError,
  }
}
