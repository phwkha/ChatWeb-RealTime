import { useEffect, useState } from 'react'
import { adminApi } from '../../services/adminApi.js'
import { getErrorMessage } from '../../services/apiClient.js'

export default function ChatModerationSection({ notify }) {
  const [enabled, setEnabled] = useState(null)
  const [loading, setLoading] = useState(true)
  const [saving, setSaving] = useState(false)
  const [loadAttempt, setLoadAttempt] = useState(0)

  useEffect(() => {
    const controller = new AbortController()
    adminApi.getChatModeration(controller.signal)
      .then(({ data }) => {
        if (!controller.signal.aborted) setEnabled(data.enabled)
      })
      .catch((error) => {
        if (!controller.signal.aborted) {
          notify(getErrorMessage(error, 'Không thể tải cài đặt kiểm duyệt.'), 'error')
        }
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false)
      })
    return () => controller.abort()
  }, [loadAttempt, notify])

  async function toggleModeration() {
    setSaving(true)
    try {
      const { data, message } = await adminApi.updateChatModeration(!enabled)
      setEnabled(data.enabled)
      notify(message || 'Đã cập nhật cài đặt kiểm duyệt tin nhắn.')
    } catch (error) {
      notify(getErrorMessage(error, 'Không thể cập nhật cài đặt kiểm duyệt.'), 'error')
    } finally {
      setSaving(false)
    }
  }

  function retryLoad() {
    setLoading(true)
    setLoadAttempt((attempt) => attempt + 1)
  }

  return (
    <section className="admin-section">
      <div className="admin-panel admin-form" aria-busy={loading || saving}>
        <header>
          <h2>Kiểm tra nội dung bằng AI</h2>
          <p>Khi bật, văn bản người dùng gửi hoặc sửa sẽ được chuyển đến OpenAI để kiểm tra.</p>
        </header>
        {loading ? (
          <p role="status">Đang tải cài đặt…</p>
        ) : enabled === null ? (
          <button className="admin-primary-button" type="button" onClick={retryLoad}>
            Tải lại cài đặt
          </button>
        ) : (
          <div>
            <p role="status">{enabled ? 'Kiểm duyệt đang bật' : 'Kiểm duyệt đang tắt'}</p>
            <button className="admin-primary-button" type="button" onClick={toggleModeration} disabled={saving}>
              {saving ? 'Đang lưu…' : enabled ? 'Tắt kiểm duyệt' : 'Bật kiểm duyệt'}
            </button>
          </div>
        )}
      </div>
    </section>
  )
}
