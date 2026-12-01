import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useSearchParams } from 'react-router-dom'
import AppRail from '../components/chat/AppRail.jsx'
import ChatSidebar from '../components/chat/ChatSidebar.jsx'
import ChatArea from '../components/chat/ChatArea.jsx'
import MessageSearchDrawer from '../components/chat/MessageSearchDrawer.jsx'
import FriendsSection from '../components/chat/FriendsSection.jsx'
import NotificationsSection from '../components/chat/NotificationsSection.jsx'
import WorldChatDrawer from '../components/chat/WorldChatDrawer.jsx'
import ConfirmActionDialog from '../components/chat/dialogs/ConfirmActionDialog.jsx'
import RevokeMessageDialog from '../components/chat/dialogs/RevokeMessageDialog.jsx'
import ReportUserDialog from '../components/chat/dialogs/ReportUserDialog.jsx'
import { displayName, isPersonOnline } from '../components/chat/Avatar.jsx'
import { useAuth } from '../context/auth-context.js'
import { useLanguage } from '../context/language-context.js'
import { useChatAudio } from '../hooks/useChatAudio.js'
import { useChatConnections } from '../hooks/useChatConnections.js'
import { useChatRealtime } from '../hooks/useChatRealtime.js'
import { useContextMenu } from '../hooks/useContextMenu.js'
import { useConversationMessages } from '../hooks/useConversationMessages.js'
import { useMessageSearch } from '../hooks/useMessageSearch.js'
import { useNotifications } from '../hooks/useNotifications.js'
import { useUserDiscovery } from '../hooks/useUserDiscovery.js'
import { isAdminAccount, isAdminUser, PERMISSIONS } from '../services/authorization.js'
import {
  getNotificationNavigationTarget,
  initialChatSection,
  isIncomingMessageBlocked,
  normalizeSearchValue,
  upsertMessage,
} from '../components/chat/chatUtils.js'
import '../styles/chat.css'

export const ACTIVE_CONVERSATION_STORAGE_KEY = 'chatweb-active-conversation'

function ChatPage() {
  const { user: currentUser, can } = useAuth()
  const { language, t } = useLanguage()
  const { playNotificationSound, playInboxSound } = useChatAudio()
  const [searchParams, setSearchParams] = useSearchParams()
  const [selectedUser, setSelectedUser] = useState(null)
  const [activeSection, setActiveSection] = useState(initialChatSection)
  const [conversationQuery, setConversationQuery] = useState('')
  const [worldOpen, setWorldOpen] = useState(() => new URLSearchParams(window.location.search).get('world') === '1')
  const [worldDraft, setWorldDraft] = useState('')
  const [toast, setToast] = useState(null)
  const [conversationMenuOpen, setConversationMenuOpen] = useState(false)
  const [confirmConversationAction, setConfirmConversationAction] = useState(null)
  const [reportDialogOpen, setReportDialogOpen] = useState(false)

  const selectedRef = useRef(null)
  const selectFriendRef = useRef(null)
  const lastSelectedUsernameRef = useRef(null)
  const conversationMenuRef = useRef(null)
  const isAdmin = isAdminUser(currentUser)
  const canSendWorldChat = Boolean(
    can
      ? (can(PERMISSIONS.USER_SEND_WORLD_CHAT) || can(PERMISSIONS.ADMIN_SEND_MESSAGE))
      : (currentUser?.permissions?.includes?.('USER_SEND_WORLD_CHAT') || isAdmin)
  )
  const currentUsernameKey = String(currentUser?.username || '').trim().toLocaleLowerCase('en-US')

  const showToast = useCallback((message, tone = 'success') => {
    setToast({ message, tone, id: Date.now() })
  }, [])

  useEffect(() => {
    if (!toast) return undefined
    const timer = window.setTimeout(() => setToast(null), 3600)
    return () => window.clearTimeout(timer)
  }, [toast])

  const { contextMenu, openContextMenu, closeContextMenu } = useContextMenu()

  const connectionsRef = useRef(null)
  const messagesStateRef = useRef(null)

  const removeConversationLocally = useCallback((username) => {
    connectionsRef.current?.setFriends((cur) => cur.filter((f) => f.username !== username))
    messagesStateRef.current?.setMessagesByUser((cur) => { const next = { ...cur }; delete next[username]; return next })
    if (selectedRef.current?.username === username) {
      selectedRef.current = null
      setSelectedUser(null)
      lastSelectedUsernameRef.current = null
      try {
        localStorage.removeItem(ACTIVE_CONVERSATION_STORAGE_KEY)
      } catch {}
      setSearchParams((prev) => {
        if (!prev.has('user')) return prev
        const next = new URLSearchParams(prev)
        next.delete('user')
        return next
      }, { replace: true })
    }
    setConversationMenuOpen(false)
    setConfirmConversationAction(null)
  }, [setSearchParams])

  const handleSelectSection = useCallback((section) => {
    setActiveSection(section)
    setSearchParams((prev) => {
      const next = new URLSearchParams(prev)
      if (section === 'chat') {
        next.delete('section')
        const activeUsername = selectedRef.current?.username
        if (activeUsername) {
          next.set('user', activeUsername)
        } else {
          next.delete('user')
        }
      } else {
        next.set('section', section)
        next.delete('user')
      }
      return next
    }, { replace: true })
  }, [setSearchParams])

  useEffect(() => {
    const sectionParam = searchParams.get('section')
    const validSection = ['chat', 'friends', 'notifications'].includes(sectionParam) ? sectionParam : 'chat'
    setActiveSection(validSection)
  }, [searchParams])

  const connections = useChatConnections({
    currentUser,
    activeSection,
    showToast,
    t,
    onAfterRemoveConversation: removeConversationLocally,
  })

  const {
    friends, setFriends, connectionsLoaded, friendRequests, sentRequests, blockedUsers,
    blockedMessageIntervals, actionPending, addFriend, acceptFriend,
    removeFriendRelation, unblockServerUser, performConversationAction,
    unblockSelectedConversation, scheduleConnectionSync,
  } = connections

  const friendNames = useMemo(() => new Set(friends.map((f) => f.username)), [friends])
  const sentNames = useMemo(() => new Set(sentRequests.map((p) => p.username)), [sentRequests])
  const blockedNames = useMemo(() => new Set(blockedUsers.map((p) => p.username)), [blockedUsers])
  const incomingRequestNames = useMemo(() => new Set(friendRequests.map((p) => p.username)), [friendRequests])
  const selectedUsername = selectedUser?.username || ''
  const selectedConversationBlocked = isIncomingMessageBlocked(blockedMessageIntervals, currentUser?.username, selectedUsername)

  const {
    searchQuery, setSearchQuery, searchType, setSearchType,
    searchResults, searching, suggestions, loadingSuggestions, loadSuggestions,
  } = useUserDiscovery({ activeSection, currentUsernameKey, language, showToast, t })

  const updatePeerPresence = useCallback((username, online) => {
    const norm = String(username || '').toLocaleLowerCase('en-US')
    if (!norm) return
    setFriends((cur) => cur.map((f) => f.username?.toLocaleLowerCase('en-US') === norm ? { ...f, online, isOnline: online } : f))
    setSelectedUser((cur) => cur?.username?.toLocaleLowerCase('en-US') === norm ? { ...cur, online, isOnline: online } : cur)
  }, [setFriends])

  const {
    notifications,
    unreadCount: unreadNotificationCount,
    loading: notificationsLoading,
    loadingMore: notificationsLoadingMore,
    hasMore: notificationsHasMore,
    loadMore: loadMoreNotifications,
    markAsRead: markNotificationRead,
    markAllAsRead: markAllNotificationsRead,
    handleRealtimeNotification,
  } = useNotifications({
    enabled: Boolean(currentUser),
    activeSection,
    currentUser,
    playNotificationSound,
    showToast,
    t,
  })

  const realtime = useChatRealtime({
    currentUser, selectedUser, activeSection, blockedMessageIntervals, language,
    playNotificationSound, playInboxSound, showToast, t,
    setMessagesByUser: (updater) => messagesState.setMessagesByUser(updater),
    messagesByUserRef: { get current() { return messagesState.messagesByUser } },
    recordMessageEdit: (...args) => messagesState.recordMessageEdit(...args),
    updateReplyMessageCache: (...args) => messagesState.updateReplyMessageCache(...args),
    removeRateLimitedMessage: (...args) => messagesState.removeRateLimitedMessage(...args),
    loadConversation: (...args) => messagesState.loadConversation(...args),
    scheduleConnectionSync, updatePeerPresence,
    onRealtimeNotification: handleRealtimeNotification,
  })

  const {
    connectionState, sendPrivateMessage, sendWorldMessage, sendWorldChat, editMessage, revokeMessage, reactToMessage, unreadCounts, unreadCountsRef,
    typingUsers, worldMessages, worldCursor, worldHasMore, worldNotifications,
    loadWorldHistory, sendTypingStatus, markAsRead,
  } = realtime

  const selectedUserIsTyping = Boolean(typingUsers[selectedUsername])

  const messagesState = useConversationMessages({
    user: currentUser, selectedUser, activeSection, connectionState, blockedMessageIntervals,
    sendPrivateMessage, sendTypingStatus, editMessage, revokeMessage, reactToMessage, showToast, t,
    selectedUserIsTyping,
  })

  useEffect(() => {
    connectionsRef.current = connections
    messagesStateRef.current = messagesState
  })

  const {
    messageSearchOpen, messageSearchQuery, messageSearchResults, messageSearchHasMore,
    messageSearchCursor, messageSearchLoading, openMessageSearch, closeMessageSearch,
    focusSearchResult, searchConversationMessages, setMessageSearchQuery,
  } = useMessageSearch({
    user: currentUser, selectedUser, blockedMessageIntervals, showToast, t,
    onFocusMessage: (msg) => {
      if (selectedUser?.username) {
        messagesState.setMessagesByUser((cur) => ({ ...cur, [selectedUser.username]: upsertMessage(cur[selectedUser.username] || [], msg) }))
      }
      messagesState.setDetailMessageId(msg.id)
    },
  })

  useEffect(() => { selectedRef.current = selectedUser }, [selectedUser])

  const totalUnreadMessages = useMemo(() => friends.reduce((total, friend) => {
    const unread = Number(unreadCounts[friend.username])
    return total + (Number.isFinite(unread) && unread > 0 ? unread : 0)
  }, 0), [friends, unreadCounts])

  const filteredFriends = useMemo(() => {
    const query = normalizeSearchValue(conversationQuery)
    if (!query) return friends
    return friends.filter((f) => normalizeSearchValue(`${displayName(f)} ${f.username || ''}`).includes(query))
  }, [conversationQuery, friends])

  const visibleSuggestions = useMemo(() => suggestions
    .filter((p) => String(p.username || '').trim().toLocaleLowerCase('en-US') !== currentUsernameKey
      && !isAdminAccount(p)
      && !friendNames.has(p.username) && !sentNames.has(p.username)
      && !blockedNames.has(p.username) && !incomingRequestNames.has(p.username))
    .sort((a, b) => Number(isPersonOnline(b)) - Number(isPersonOnline(a)))
    .slice(0, 8), [blockedNames, currentUsernameKey, friendNames, incomingRequestNames, sentNames, suggestions])

  const selectFriend = useCallback((friend) => {
    messagesStateRef.current?.setReactionPickerMessageId(null)
    messagesStateRef.current?.setDetailMessageId(null)
    messagesStateRef.current?.setEditHistoryMessageId(null)
    closeContextMenu()
    selectedRef.current = friend
    setSelectedUser(friend)
    lastSelectedUsernameRef.current = friend?.username ? String(friend.username).toLocaleLowerCase('en-US') : null
    setActiveSection('chat')
    setWorldOpen(false)
    if (friend?.username) {
      const unread = Number(unreadCountsRef?.current?.[friend.username] ?? 0)
      if (unread > 0) {
        markAsRead(friend.username)
      }
      messagesStateRef.current?.scrollToBottom(true)
      try {
        localStorage.setItem(ACTIVE_CONVERSATION_STORAGE_KEY, friend.username)
      } catch {}
      setSearchParams((prev) => {
        const next = new URLSearchParams(prev)
        next.delete('section')
        if (prev.get('user') === friend.username && !prev.has('section')) return prev
        next.set('user', friend.username)
        return next
      }, { replace: true })
    }
  }, [closeContextMenu, markAsRead, setSearchParams, unreadCountsRef])

  useEffect(() => { selectFriendRef.current = selectFriend }, [selectFriend])

  const handleNotificationClick = useCallback((notification) => {
    if (!notification) return

    if (!notification.isRead && notification.id !== null && notification.id !== undefined && notification.id !== '') {
      void markNotificationRead(notification.id)
    }

    const nav = getNotificationNavigationTarget(notification)
    if (!nav) return

    if (nav.section === 'friends') {
      handleSelectSection('friends')
      setWorldOpen(false)
      if (setSearchQuery) setSearchQuery('')
      return
    }

    if (nav.section === 'chat' && nav.targetUsername) {
      handleSelectSection('chat')
      setWorldOpen(false)
      const friend = friends.find((f) => (
        String(f.username || '').toLocaleLowerCase('en-US') === nav.targetUsername.toLocaleLowerCase('en-US')
      ))
      selectFriend(friend || nav.userFallback || { username: nav.targetUsername })
    }
  }, [friends, handleSelectSection, markNotificationRead, selectFriend, setSearchQuery, setWorldOpen])

  const clearActiveConversation = useCallback(() => {
    selectedRef.current = null
    setSelectedUser(null)
    lastSelectedUsernameRef.current = null
    try {
      localStorage.removeItem(ACTIVE_CONVERSATION_STORAGE_KEY)
    } catch {}
    setSearchParams((prev) => {
      if (!prev.has('user')) return prev
      const next = new URLSearchParams(prev)
      next.delete('user')
      return next
    }, { replace: true })
  }, [setSearchParams])

  const restoredRef = useRef(false)

  useEffect(() => {
    if (!connectionsLoaded) return

    const rawQueryUser = searchParams.get('user')?.trim()
    const queryUser = rawQueryUser ? rawQueryUser.toLocaleLowerCase('en-US') : null
    const querySection = searchParams.get('section')?.trim()
    const isNonChatSection = querySection && querySection !== 'chat'

    const storedUser = (() => {
      try {
        return localStorage.getItem(ACTIVE_CONVERSATION_STORAGE_KEY)?.trim()
      } catch {
        return null
      }
    })()

    // If no queryUser in URL on initial mount, check if localStorage has one (only if not on a non-chat section)
    if (!queryUser && !restoredRef.current && storedUser && !isNonChatSection) {
      restoredRef.current = true
      const match = friends.find((f) => (
        String(f.username || '').toLocaleLowerCase('en-US') === storedUser.toLocaleLowerCase('en-US')
      ))
      if (match) {
        selectFriendRef.current(match)
        return
      } else {
        try { localStorage.removeItem(ACTIVE_CONVERSATION_STORAGE_KEY) } catch {}
      }
    }

    restoredRef.current = true

    if (queryUser) {
      if (
        selectedRef.current?.username?.toLocaleLowerCase('en-US') === queryUser ||
        lastSelectedUsernameRef.current === queryUser
      ) {
        return
      }
      const match = friends.find((f) => (
        String(f.username || '').toLocaleLowerCase('en-US') === queryUser
      ))
      if (match) {
        selectFriendRef.current(match)
      } else {
        try { localStorage.removeItem(ACTIVE_CONVERSATION_STORAGE_KEY) } catch {}
        setSearchParams((prev) => {
          if (!prev.has('user')) return prev
          const next = new URLSearchParams(prev)
          next.delete('user')
          return next
        }, { replace: true })
      }
    }
  }, [connectionsLoaded, friends, searchParams, setSearchParams])

  const latestWorldMessage = worldMessages.length ? worldMessages[worldMessages.length - 1] : null

  return (
    <main className="chat-app">
      <AppRail
        activeSection={activeSection} online={connectionState === 'connected'}
        totalUnreadMessages={totalUnreadMessages} friendRequestCount={friendRequests.length}
        worldNotificationCount={worldNotifications.length}
        unreadNotificationCount={unreadNotificationCount}
        onSelectSection={handleSelectSection}
        onOpenWorld={() => setWorldOpen(true)}
      />

      <ChatSidebar
        activeSection={activeSection} conversationQuery={conversationQuery}
        onConversationQueryChange={setConversationQuery} friends={friends}
        filteredFriends={filteredFriends} selectedUser={selectedUser}
        onSelectFriend={selectFriend} unreadCounts={unreadCounts} typingUsers={typingUsers}
        currentUserWithPresence={{ ...currentUser, isOnline: connectionState === 'connected' }}
        currentUser={currentUser} isAdmin={isAdmin} t={t}
        onOpenFriendsSection={() => handleSelectSection('friends')}
      />

      <ChatArea
        activeSection={activeSection} selectedUser={selectedUser} currentUser={currentUser}
        connectionState={connectionState} selectedConversationBlocked={selectedConversationBlocked}
        selectedUserIsTyping={selectedUserIsTyping} conversationMenuOpen={conversationMenuOpen}
        conversationMenuRef={conversationMenuRef} latestWorldMessage={latestWorldMessage}
        language={language} t={t} onOpenWorld={() => setWorldOpen(true)}
        onBack={clearActiveConversation}
        onToggleMenu={() => setConversationMenuOpen((cur) => !cur)}
        onOpenSearch={() => { setConversationMenuOpen(false); openMessageSearch() }}
        onUnblockConversation={() => { void unblockSelectedConversation(selectedUser); setConversationMenuOpen(false) }}
        onConfirmBlock={() => { setConversationMenuOpen(false); setConfirmConversationAction('block') }}
        onConfirmUnfriend={() => { setConversationMenuOpen(false); setConfirmConversationAction('unfriend') }}
        onOpenReport={() => { setConversationMenuOpen(false); setReportDialogOpen(true) }}
        onOpenFriendsSection={() => handleSelectSection('friends')}
        messagesState={messagesState} contextMenu={contextMenu}
        closeContextMenu={closeContextMenu} openContextMenu={openContextMenu} showToast={showToast}
      />

      {activeSection === 'friends' && (
        <FriendsSection
          searchQuery={searchQuery} onSearchQueryChange={setSearchQuery}
          searchType={searchType} onSearchTypeChange={setSearchType}
          friendRequests={friendRequests} sentRequests={sentRequests} blockedUsers={blockedUsers}
          visibleSuggestions={visibleSuggestions} searchResults={searchResults} searching={searching}
          loadingSuggestions={loadingSuggestions} friendNames={friendNames} sentNames={sentNames}
          blockedNames={blockedNames} t={t}
          onAcceptFriend={async (p) => { await acceptFriend(p); selectFriend(p) }}
          onRemoveFriendRelation={removeFriendRelation} onUnblockUser={unblockServerUser}
          onAddFriend={addFriend} onSelectFriend={selectFriend} onRefreshSuggestions={loadSuggestions}
        />
      )}

      <MessageSearchDrawer
        isOpen={messageSearchOpen && Boolean(selectedUser)} selectedUser={selectedUser}
        user={currentUser} query={messageSearchQuery} results={messageSearchResults}
        loading={messageSearchLoading} hasMore={messageSearchHasMore} cursor={messageSearchCursor}
        language={language} t={t} onClose={closeMessageSearch} onChangeQuery={setMessageSearchQuery}
        onFocusResult={focusSearchResult} onLoadMore={searchConversationMessages}
      />

      {activeSection === 'notifications' && (
        <NotificationsSection
          notifications={notifications}
          unreadCount={unreadNotificationCount}
          loading={notificationsLoading}
          loadingMore={notificationsLoadingMore}
          hasMore={notificationsHasMore}
          onLoadMore={loadMoreNotifications}
          onMarkAllAsRead={markAllNotificationsRead}
          onNotificationClick={handleNotificationClick}
          language={language}
          t={t}
        />
      )}

      <WorldChatDrawer
        isOpen={worldOpen} worldMessages={worldMessages} worldHasMore={worldHasMore}
        worldCursor={worldCursor} worldDraft={worldDraft} isAdmin={isAdmin}
        canBroadcast={canSendWorldChat}
        language={language} t={t} onClose={() => setWorldOpen(false)}
        onLoadOlder={loadWorldHistory} onChangeDraft={setWorldDraft}
        onSubmitBroadcast={(e) => {
          e.preventDefault()
          const c = worldDraft.trim()
          if (!c || !canSendWorldChat) return
          const sent = sendWorldChat ? sendWorldChat({ content: c }) : sendWorldMessage({ content: c, survivalTime: null })
          if (sent) setWorldDraft('')
          else showToast(t('socketError'), 'error')
        }}
      />

      <ConfirmActionDialog
        action={confirmConversationAction} selectedUser={selectedUser} pending={actionPending}
        t={t} onClose={() => setConfirmConversationAction(null)}
        onConfirm={async () => {
          await performConversationAction(selectedUser, confirmConversationAction)
          setConfirmConversationAction(null)
        }}
      />

      <RevokeMessageDialog
        message={messagesState.revokeTargetMessage} pending={messagesState.messageActionPending}
        t={t} onClose={() => !messagesState.messageActionPending && messagesState.setRevokeTargetMessage(null)}
        onConfirm={messagesState.revokeChatMessage}
      />

      <ReportUserDialog
        isOpen={reportDialogOpen && Boolean(selectedUser)} selectedUser={selectedUser}
        t={t} onClose={() => setReportDialogOpen(false)}
        onSubmitSuccess={(msg) => showToast(msg, 'success')}
      />

      {toast && (
        <div className={`chat-toast chat-toast--${toast.tone}`} role="status">
          <span>{toast.tone === 'error' ? '!' : '✓'}</span>{toast.message}
        </div>
      )}
    </main>
  )
}

export default ChatPage
