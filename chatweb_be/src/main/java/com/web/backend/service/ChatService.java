package com.web.backend.service;

import com.web.backend.controller.request.ChatMessageRequest;
import com.web.backend.controller.request.EditMessageRequest;
import com.web.backend.controller.request.MessageSystemRequest;
import com.web.backend.controller.request.ReactionRequest;
import com.web.backend.controller.request.RevokeMessageRequest;
import com.web.backend.controller.request.WorldChatRequest;
import com.web.backend.model.postgres.UserEntity;

public interface ChatService {
    void sendPrivateMessage(String sender, ChatMessageRequest request);

    void editMessage(String senderUsername, EditMessageRequest request);

    void revokeMessage(String senderUsername, RevokeMessageRequest request);

    void reactToMessage(String senderUsername, ReactionRequest request);

    void sendSystemMessage(String currentUsername, MessageSystemRequest request);

    void sendWorldChatMessage(UserEntity user, WorldChatRequest request);
}
