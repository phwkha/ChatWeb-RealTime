package com.web.backend.service;

import com.web.backend.controller.request.MarkReadRequest;
import com.web.backend.controller.response.ChatMessageResponse;
import com.web.backend.controller.response.CursorResponse;
import com.web.backend.controller.response.MessageSystemResponse;
import com.web.backend.controller.response.UnreadCountsResponse;

public interface MessageService {
        CursorResponse<ChatMessageResponse> findPrivateMessageWithCursor(String user1, String user2, String cursorStr,
                        int size);

        CursorResponse<MessageSystemResponse> findSystemMessageWithCursor(String cursorStr, int size);

        UnreadCountsResponse getUnreadMessageCounts(String recipientUsername);

        void markMessagesAsRead(String recipientUsername, MarkReadRequest request);

        ChatMessageResponse getMessageById(String messageId, String currentUsername);

        CursorResponse<ChatMessageResponse> searchMessages(String currentUser, String otherUser,
                        String keyword, String cursorStr, int size);
}
