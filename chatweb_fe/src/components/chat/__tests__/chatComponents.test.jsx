import React, { useState } from 'react'
import { render, screen, fireEvent, within } from '@testing-library/react'
import { describe, it, expect, vi } from 'vitest'
import ChatSidebar from '../ChatSidebar.jsx'
import FriendsSection from '../FriendsSection.jsx'
import ChatHeader from '../ChatHeader.jsx'
import MessageItem from '../MessageItem.jsx'
import MessageStream from '../MessageStream.jsx'
import MessageComposer from '../MessageComposer.jsx'
import ConfirmActionDialog from '../dialogs/ConfirmActionDialog.jsx'
import RevokeMessageDialog from '../dialogs/RevokeMessageDialog.jsx'
import ReportUserDialog from '../dialogs/ReportUserDialog.jsx'
import MessageContextMenu from '../MessageContextMenu.jsx'

describe('Extracted Chat Components', () => {
  const mockT = (key) => key

  it('renders ChatSidebar with friends list and profile', () => {
    const onSelectFriend = vi.fn()
    const friends = [{ username: 'john', firstName: 'John', lastName: 'Doe' }]

    render(
      <ChatSidebar
        activeSection="chat"
        conversationQuery=""
        onConversationQueryChange={() => {}}
        friends={friends}
        filteredFriends={friends}
        selectedUser={null}
        onSelectFriend={onSelectFriend}
        unreadCounts={{ john: 2 }}
        typingUsers={{}}
        currentUserWithPresence={{ username: 'me', isOnline: true }}
        currentUser={{ username: 'me' }}
        isAdmin={true}
        t={mockT}
        onOpenFriendsSection={() => {}}
      />
    )

    expect(screen.getByText('conversations')).toBeInTheDocument()
    expect(screen.getByText('John Doe')).toBeInTheDocument()
    expect(screen.getByText('2')).toBeInTheDocument()

    fireEvent.click(screen.getByText('John Doe'))
    expect(onSelectFriend).toHaveBeenCalledWith(friends[0])
  })

  it('renders ChatHeader with peer info and dropdown actions', () => {
    const onBack = vi.fn()
    const onToggleMenu = vi.fn()
    const selectedUser = { username: 'alice', firstName: 'Alice', isOnline: true }

    render(
      <ChatHeader
        selectedUser={selectedUser}
        connectionState="connected"
        conversationMenuOpen={true}
        conversationMenuRef={{ current: null }}
        selectedConversationBlocked={false}
        isTyping={false}
        t={mockT}
        onBack={onBack}
        onToggleMenu={onToggleMenu}
        onOpenSearch={() => {}}
        onUnblock={() => {}}
        onConfirmBlock={() => {}}
        onConfirmUnfriend={() => {}}
        onOpenReport={() => {}}
      />
    )

    expect(screen.getByText('Alice')).toBeInTheDocument()
    expect(screen.getByText('online')).toBeInTheDocument()
    expect(screen.getByText('searchMessages')).toBeInTheDocument()
    expect(screen.getByText('blockMessages')).toBeInTheDocument()
    expect(screen.getByText('unfriend')).toBeInTheDocument()

    fireEvent.click(screen.getByLabelText('Back'))
    expect(onBack).toHaveBeenCalled()
  })

  it('hides online indicators in the request and blocked lists', () => {
    render(
      <FriendsSection
        searchQuery=""
        friendRequests={[{ username: 'incoming', online: true }]}
        sentRequests={[{ username: 'outgoing', online: true }]}
        blockedUsers={[{ username: 'blocked', online: true }]}
        t={mockT}
      />
    )

    for (const username of ['incoming', 'outgoing', 'blocked']) {
      const row = screen.getByText(`@${username}`).closest('article')
      expect(row.querySelector('.cw-avatar > i')).toBeNull()
    }
  })

  it('renders MessageItem with reactions and bubble content', () => {
    const message = {
      id: 'msg-1',
      sender: 'alice',
      content: 'Hello world',
      timestamp: new Date().toISOString(),
      status: 'SENT',
      reactions: { bob: 'LIKE' },
    }

    render(
      <MessageItem
        message={message}
        messageKey="msg-1"
        selectedUser={{ username: 'alice' }}
        user={{ username: 'bob' }}
        isMine={false}
        isGrouped={false}
        isSearchTarget={false}
        showActions={false}
        showDetails={true}
        isReactionPickerOpen={false}
        isEditHistoryOpen={false}
        isEditing={false}
        editingContent=""
        reactionSubmitting={false}
        messageActionPending={false}
        connectionState="connected"
        language="en"
        t={mockT}
        onContextMenu={() => {}}
        onBubbleClick={() => {}}
        onBubbleKeyDown={() => {}}
        onToggleReactionPicker={() => {}}
        onToggleEditHistory={() => {}}
        onSelectReaction={() => {}}
        onRetry={() => {}}
        onBeginEdit={() => {}}
        onSaveEdit={() => {}}
        onCancelEdit={() => {}}
        onChangeEditContent={() => {}}
        onRevokeClick={() => {}}
      />
    )

    expect(screen.getByText('Hello world')).toBeInTheDocument()
    expect(screen.getAllByText('👍')[0]).toBeInTheDocument()
  })

  it('opens the first message’s edit history in a modal', () => {
    const editedAt = '2026-12-06T07:00:00Z'
    const message = { id: 'first-message', sender: 'bob', content: 'Edited text', edited: true, timestamp: editedAt }

    function Conversation() {
      const [editHistoryMessageId, setEditHistoryMessageId] = useState(null)
      return (
        <MessageStream
          activeMessages={[message]}
          user={{ username: 'bob' }}
          selectedUser={{ username: 'alice' }}
          language="en"
          t={mockT}
          editHistoryMessageId={editHistoryMessageId}
          setEditHistoryMessageId={setEditHistoryMessageId}
          messageEditHistory={{ 'bob:first-message': [{ content: 'Original text', editedAt }] }}
          setReactionPickerMessageId={() => {}}
        />
      )
    }

    render(<Conversation />)
    const toggle = screen.getByRole('button', { name: 'editedLabel' })
    fireEvent.click(toggle)

    const history = screen.getByRole('dialog', { name: 'editHistoryTitle' })
    expect(toggle).toHaveAttribute('aria-controls', history.id)
    expect(toggle).toHaveAttribute('aria-expanded', 'true')
    expect(within(history).getByText('Original text')).toBeVisible()

    fireEvent.click(within(history).getByRole('button', { name: 'cancel' }))
    expect(history).not.toBeInTheDocument()
    expect(toggle).toHaveAttribute('aria-expanded', 'false')
  })

  it('renders MessageComposer with input and submit', () => {
    const onSubmit = vi.fn((e) => e.preventDefault())
    const onDraftChange = vi.fn()

    render(
      <MessageComposer
        messageDraft="New draft"
        rateLimitRemaining={0}
        uploadingMedia={false}
        connectionState="connected"
        emojiPickerOpen={false}
        mediaInputRef={{ current: null }}
        messageInputRef={{ current: null }}
        t={mockT}
        onSubmit={onSubmit}
        onDraftChange={onDraftChange}
        onMediaSelect={() => {}}
        onToggleEmojiPicker={() => {}}
        onInsertEmoji={() => {}}
      />
    )

    const input = screen.getByDisplayValue('New draft')
    expect(input).toBeInTheDocument()

    fireEvent.change(input, { target: { value: 'Updated' } })
    expect(onDraftChange).toHaveBeenCalled()

    fireEvent.submit(input.closest('form'))
    expect(onSubmit).toHaveBeenCalled()
  })

  it('renders ConfirmActionDialog and confirms', () => {
    const onConfirm = vi.fn()
    const onClose = vi.fn()

    render(
      <ConfirmActionDialog
        action="block"
        selectedUser={{ username: 'badguy' }}
        pending={false}
        t={mockT}
        onClose={onClose}
        onConfirm={onConfirm}
      />
    )

    expect(screen.getByText('blockConfirmTitle')).toBeInTheDocument()
    expect(screen.getByText('@badguy')).toBeInTheDocument()

    fireEvent.click(screen.getByText('confirm'))
    expect(onConfirm).toHaveBeenCalled()

    fireEvent.click(screen.getByText('cancel'))
    expect(onClose).toHaveBeenCalled()
  })

  it('renders RevokeMessageDialog and confirms', () => {
    const onConfirm = vi.fn()

    render(
      <RevokeMessageDialog
        message={{ id: 'm1', content: 'Secret text' }}
        pending={false}
        t={mockT}
        onClose={() => {}}
        onConfirm={onConfirm}
      />
    )

    expect(screen.getByText('revokeMessageTitle')).toBeInTheDocument()
    expect(screen.getByText('Secret text')).toBeInTheDocument()

    fireEvent.click(screen.getByText('revokeMessage'))
    expect(onConfirm).toHaveBeenCalled()
  })

  it('renders ReportUserDialog', () => {
    const onClose = vi.fn()

    render(
      <ReportUserDialog
        isOpen={true}
        selectedUser={{ username: 'spammer' }}
        t={mockT}
        onClose={onClose}
      />
    )

    expect(screen.getByText('reportTitle')).toBeInTheDocument()
    expect(screen.getByText('@spammer')).toBeInTheDocument()

    fireEvent.click(screen.getByText('cancel'))
    expect(onClose).toHaveBeenCalled()
  })

  it('renders MessageItem in editing mode and triggers save and cancel', () => {
    const onSaveEdit = vi.fn()
    const onCancelEdit = vi.fn()
    const onChangeEditContent = vi.fn()
    const message = {
      id: 'msg-1',
      sender: 'bob',
      content: 'Original text',
      timestamp: new Date().toISOString(),
      status: 'SENT',
    }

    render(
      <MessageItem
        message={message}
        messageKey="msg-1"
        selectedUser={{ username: 'alice' }}
        user={{ username: 'bob' }}
        isMine={true}
        isGrouped={false}
        isSearchTarget={false}
        showActions={false}
        showDetails={false}
        isReactionPickerOpen={false}
        isEditHistoryOpen={false}
        isEditing={true}
        editingContent="Updated text"
        reactionSubmitting={false}
        messageActionPending={false}
        connectionState="connected"
        language="en"
        t={mockT}
        onContextMenu={() => {}}
        onBubbleClick={() => {}}
        onBubbleKeyDown={() => {}}
        onToggleReactionPicker={() => {}}
        onToggleEditHistory={() => {}}
        onSelectReaction={() => {}}
        onRetry={() => {}}
        onBeginEdit={() => {}}
        onSaveEdit={onSaveEdit}
        onCancelEdit={onCancelEdit}
        onChangeEditContent={onChangeEditContent}
      />
    )

    const input = screen.getByDisplayValue('Updated text')
    expect(input).toBeInTheDocument()

    fireEvent.click(screen.getByText('save'))
    expect(onSaveEdit).toHaveBeenCalledWith(message)

    fireEvent.click(screen.getByText('cancel'))
    expect(onCancelEdit).toHaveBeenCalled()
  })

  it('triggers onContextMenu when more button in reaction-picker is clicked', () => {
    const onContextMenu = vi.fn()
    const message = {
      id: 'msg-1',
      sender: 'alice',
      content: 'Hello',
      timestamp: new Date().toISOString(),
      status: 'SENT',
    }

    render(
      <MessageItem
        message={message}
        messageKey="msg-1"
        selectedUser={{ username: 'alice' }}
        user={{ username: 'bob' }}
        isMine={false}
        isGrouped={false}
        isSearchTarget={false}
        showActions={false}
        showDetails={false}
        isReactionPickerOpen={true}
        isEditHistoryOpen={false}
        isEditing={false}
        editingContent=""
        reactionSubmitting={false}
        messageActionPending={false}
        connectionState="connected"
        language="en"
        t={mockT}
        onContextMenu={onContextMenu}
        onBubbleClick={() => {}}
        onBubbleKeyDown={() => {}}
        onToggleReactionPicker={() => {}}
        onToggleEditHistory={() => {}}
        onSelectReaction={() => {}}
        onRetry={() => {}}
        onBeginEdit={() => {}}
        onSaveEdit={() => {}}
        onCancelEdit={() => {}}
        onChangeEditContent={() => {}}
      />
    )

    const moreBtn = screen.getByLabelText('messageMenu')
    expect(moreBtn).toBeInTheDocument()

    fireEvent.click(moreBtn)
    expect(onContextMenu).toHaveBeenCalledWith(expect.anything(), message, 'msg-1')
  })

  it('calls onClose and onBeginEdit when edit is clicked in MessageContextMenu', () => {
    const onClose = vi.fn()
    const onBeginEdit = vi.fn()
    const message = {
      id: 'msg-1',
      sender: 'bob',
      content: 'Edit me',
      contentType: 'TEXT',
    }

    render(
      <MessageContextMenu
        menu={{ message, x: 100, y: 100 }}
        user={{ username: 'bob' }}
        t={mockT}
        onClose={onClose}
        onBeginEdit={onBeginEdit}
        onToggleReaction={() => {}}
        onCopy={() => {}}
        onReply={() => {}}
        onRevoke={() => {}}
      />
    )

    fireEvent.click(screen.getByText('editMessage'))
    expect(onClose).toHaveBeenCalled()
    expect(onBeginEdit).toHaveBeenCalledWith(message)
  })
})
