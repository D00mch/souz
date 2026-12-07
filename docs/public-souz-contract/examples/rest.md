# A conversation over HTTP

Set `SOUZ_URL` to the service origin and `SOUZ_PROXY_TOKEN` to the integration's proxy credential. Configure the integration's webhook or delivery MCP provider on the server. These Bash examples use curl and jq. The same operations have editable examples in Swagger UI at `/docs`.

```bash
user_id=550e8400-e29b-41d4-a716-446655440000
headers=(-H "X-Souz-Proxy-Auth: $SOUZ_PROXY_TOKEN" -H "X-User-Id: $user_id" -H 'Content-Type: application/json')
chat_id=$(curl -fsS "${headers[@]}" "$SOUZ_URL/v1/chats" -d "{
  \"userId\":\"$user_id\",\"clientType\":\"backend\",\"requestId\":\"create-01\",
  \"parameters\":{\"orionDeviceId\":\"speaker-01\"}
}" | jq -er .chat.id)
chat="$SOUZ_URL/v1/chats/$chat_id"

receipt=$(curl -fsS "${headers[@]}" "$chat/turns" -d "$(jq -n --arg user "$user_id" '{
  requestId: "turn-01",
  payload: {
    device: {userId: $user, deviceId: "speaker-01", deviceType: "tv_box", capabilities: ["speech"]},
    history: [
      {role: "user", content: {type: "text", source: "text", text: "Which day follows Monday?"}},
      {role: "assistant", content: {type: "text", source: "text", text: "Tuesday."}}
    ],
    content: {type: "text", source: "text", text: "And after that?"}
  }
}')")
thread="$chat/threads/$(jq -er .thread.id <<<"$receipt")"
curl -fsS "${headers[@]}" "$thread?clientType=backend"
curl -fsS "${headers[@]}" "$chat/events?afterSeq=0"
curl -fsS "${headers[@]}" "$thread/result"
```

Submission returns HTTP 202. The task sees both history entries in order before the question. The result endpoint returns 204 while the task is running. On completion the configured webhook receives the same envelope as the result read.

```json
{"eventId":"263514af-bbb8-4089-ad07-25a8e7c9f96a:final","type":"thread.completed","chatId":"195583c6-af01-4b18-a567-234f91733290","threadId":"263514af-bbb8-4089-ad07-25a8e7c9f96a","requestId":"turn-01","deviceId":"speaker-01","payload":{"response":"Wednesday."}}
```

- For a synchronous response, submit to `$chat/turns?waitSeconds=15`. A new turn returns its final envelope with HTTP 200 if it finishes within the wait. Otherwise it returns the 202 receipt. The maximum wait is 30 seconds. Configured callbacks run independently.
- For final delivery through MCP, set `payload.deliveryMode` to `"tool"`. Souz calls the configured provider's `deliver_answer` with the terminal envelope as arguments. Ordinary MCP tool calls carry chat, thread and call IDs in the request headers.
- To continue an active thread, send a new `requestId` and the receipt's `thread.id` as top-level `threadId`. Retry a submission with its original ID and body to recover the 202 receipt. Over WebSocket, add `kind: "message.submit"` and `chatId` to the same body. Both transports report `duplicate: true` for the replay and `idempotency_conflict` for a changed payload.
- To append history independently, post `{"requestId":"history-01","payload":{"role":"user","content":{"type":"text","source":"text","text":"I start my week on Monday."}}}` to `$chat/history`.
- To cancel an active thread, run `curl -fsS "${headers[@]}" "$thread/cancel" -d '{"requestId":"cancel-01"}'`. Read durable events after the last processed sequence. Intermediate assistant messages require a live WebSocket or a configured progress webhook.
