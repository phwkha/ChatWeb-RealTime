import React from 'react'
import { render, screen, fireEvent } from '@testing-library/react'
import { describe, it, expect, vi, beforeEach } from 'vitest'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import AppRail from '../AppRail.jsx'
import * as authContext from '../../../context/auth-context.js'
import * as languageContext from '../../../context/language-context.js'

vi.mock('../../../context/auth-context.js', () => ({
  useAuth: vi.fn(),
}))

vi.mock('../../../context/language-context.js', () => ({
  useLanguage: vi.fn(),
}))

describe('AppRail Component', () => {
  const mockUser = { username: 'testuser', firstName: 'Test', lastName: 'User', role: 'USER' }
  const mockT = (key) => key

  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(authContext.useAuth).mockReturnValue({
      user: mockUser,
      logout: vi.fn(),
    })
    vi.mocked(languageContext.useLanguage).mockReturnValue({
      language: 'vi',
      setLanguage: vi.fn(),
      t: mockT,
    })
  })

  it('does NOT render red badge on friends button even when friendRequestCount > 0', () => {
    render(
      <MemoryRouter>
        <AppRail
          activeSection="chat"
          online={true}
          totalUnreadMessages={0}
          friendRequestCount={5}
          unreadNotificationCount={0}
          onSelectSection={vi.fn()}
        />
      </MemoryRouter>
    )

    const friendsBtn = screen.getByTitle('friends')
    expect(friendsBtn).toBeInTheDocument()
    // Should not contain badge span with count
    expect(friendsBtn.querySelector('span')).toBeNull()
    expect(friendsBtn.classList.contains('rail-badge')).toBe(false)
  })

  it('renders badges on chat and notifications buttons when unread counts > 0', () => {
    render(
      <MemoryRouter>
        <AppRail
          activeSection="chat"
          online={true}
          totalUnreadMessages={3}
          friendRequestCount={5}
          unreadNotificationCount={7}
          onSelectSection={vi.fn()}
        />
      </MemoryRouter>
    )

    const chatBtn = screen.getByTitle('conversations')
    expect(chatBtn.querySelector('span')?.textContent).toBe('3')

    const notifBtn = screen.getByTitle('notifications')
    expect(notifBtn.querySelector('span')?.textContent).toBe('7')

    const friendsBtn = screen.getByTitle('friends')
    expect(friendsBtn.querySelector('span')).toBeNull()
  })

  it('calls onSelectSection when buttons are clicked', () => {
    const onSelectSection = vi.fn()
    render(
      <MemoryRouter>
        <AppRail
          activeSection="chat"
          online={true}
          totalUnreadMessages={0}
          friendRequestCount={0}
          unreadNotificationCount={0}
          onSelectSection={onSelectSection}
        />
      </MemoryRouter>
    )

    fireEvent.click(screen.getByTitle('friends'))
    expect(onSelectSection).toHaveBeenCalledWith('friends')

    fireEvent.click(screen.getByTitle('notifications'))
    expect(onSelectSection).toHaveBeenCalledWith('notifications')

    fireEvent.click(screen.getByTitle('conversations'))
    expect(onSelectSection).toHaveBeenCalledWith('chat')
  })

  it('renders My Reports item in the settings account menu and navigates to reports tab', () => {
    const onSelectSettings = vi.fn()
    render(
      <MemoryRouter>
        <AppRail
          activeSection="settings"
          online={true}
          onSelectSettings={onSelectSettings}
        />
      </MemoryRouter>
    )

    // Open account menu
    const menuButton = screen.getByLabelText('accountMenu')
    fireEvent.click(menuButton)

    // Check myReports item
    const reportsBtn = screen.getByText('myReports')
    expect(reportsBtn).toBeInTheDocument()

    // Click myReports
    fireEvent.click(reportsBtn.closest('button'))
    expect(onSelectSettings).toHaveBeenCalledWith('reports')
  })

  it('logs out from the account menu and navigates to login', async () => {
    const logout = vi.fn().mockResolvedValue(undefined)
    vi.mocked(authContext.useAuth).mockReturnValue({ user: mockUser, logout })

    render(
      <MemoryRouter initialEntries={['/chat']}>
        <Routes>
          <Route path="/chat" element={<AppRail />} />
          <Route path="/login" element={<h1>Login</h1>} />
        </Routes>
      </MemoryRouter>
    )

    fireEvent.click(screen.getByRole('button', { name: 'accountMenu' }))
    fireEvent.click(screen.getByRole('menuitem', { name: 'logout' }))

    expect(logout).toHaveBeenCalledOnce()
    expect(await screen.findByRole('heading', { name: 'Login' })).toBeInTheDocument()
  })
})

