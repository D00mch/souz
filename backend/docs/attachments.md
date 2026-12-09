# Attachment contracts

[FileContent](../../llms/src/main/kotlin/ru/souz/llms/FileContent.kt) carries an immutable, owner-bound file reference. Require owner-scoped lookup for access and keep URLs, credentials, and host paths out of message metadata. [Attachment storage](../src/main/kotlin/ru/souz/backend/attachments/AttachmentStorage.kt) · [S3 configuration and retention](s3-storage.md)

## Tools and selection

With S3 configured, the enabled-tool catalogue exposes preparation, attachment, and detachment. Preparing a working copy or saving a workspace file requires Docker isolation because LOCAL workspaces are shared. Selecting an available stored file by ID uses owner-scoped metadata in either mode without resolving a sandbox. Detachment changes only the selection and needs neither storage nor a sandbox, even after expiry. [Attachment tools](../src/main/kotlin/ru/souz/backend/attachments/AttachmentTools.kt) · [Workspace access](../src/main/kotlin/ru/souz/backend/attachments/BackendAttachmentAccess.kt) · [Workspace save budgets](s3-storage.md#workspace-save-budgets)

Message `files` describe available artifacts. Only trusted tool results change reply selection, in call order. Reject an over-limit selection change as a whole and keep saved artifacts available. Subagents return references without selecting the parent's reply. Propagate cancellation and keep raw exception messages and transport secrets out of tool errors and logs. [Selection rules and limits](../../agent/src/main/kotlin/ru/souz/agent/nodes/ReplyFileSelection.kt) · [Composite commands](../../docs/composite-skill-commands.md)

## Voice input and replies

A user message can carry audio with or without a text caption. The backend adds transcripts from the active turn to the model request. Model routing and follow-ups share in-flight STT under the turn’s cancellation scope. Earlier turns and summarization use saved transcripts only. An unavailable transcript carries a safe error or a missing-transcript status alongside the file ID. The original message retains its text and file references.

`TranscribeAttachment(fileId)` checks ownership, expiry and the stored audio type before accessing the transcript. On a cache miss, the owner's Docker sandbox probes the duration with `ffprobe` (30 seconds) and uses `ffmpeg` (60 seconds) to produce mono 16-bit PCM WAV at 16 kHz. Both the probed and converted duration must fit ten minutes. The backend sends the WAV and model as multipart form data to the configured STT endpoint (180 seconds). The transcript is stored under the same owner and keyed by source file and STT route.

`SynthesizeVoice(text)` sends up to 4,000 UTF-16 units to Orion using `model=orion-tts` and `response_format=opus` (75 seconds). A complete Ogg/Opus result within the configured file limit becomes an available voice file. Select it using `AttachFileToReply(fileId, presentation="voice")`. Synthesis and stored-file selection work in LOCAL and Docker modes. Input conversion requires the runtime image containing FFmpeg.

The graph counts projected transcripts before checking the context window and compacting the completed history. Webhook speech calls consume the event and owner call budgets and use the OpenAI-compatible provider concurrency pool.

Identical synthesis requests in the same execution reuse a saved result. Durable owner/execution receipts prevent repeating an uncertain provider call during replay. An explicit transcription can retry a failed automatic attempt. [Attachment storage and limits](s3-storage.md) · [Voice processing](../src/main/kotlin/ru/souz/backend/attachments/AttachmentVoice.kt)

| Setting | Value |
| --- | --- |
| `SOUZ_ATTACHMENTS_MEDIA_API_KEY` | Server-owned STT bearer token. Required for new transcriptions. |
| `SOUZ_ATTACHMENTS_STT_ENDPOINT` | Defaults to `https://api.openai.com/v1/audio/transcriptions`. |
| `SOUZ_ATTACHMENTS_STT_MODEL` | Defaults to `gpt-4o-mini-transcribe`. Set the model ID supported by the endpoint. |
| `SOUZ_ATTACHMENTS_TTS_ENDPOINT` | Orion speech URL, e.g. `http://orion:8092/v1/audio/speech`. Required for synthesis. |
| `SOUZ_ATTACHMENTS_TTS_VOICE` | Defaults to `joy`. Also accepts `sber`, `afina` and `eva`. |

## Prepared working copies

`PrepareAttachment(fileId)` exposes an owner-scoped read-only copy at `/souz-attachments/<fileId>/<name>`. Copy it into the workspace to edit or retain it. Existing workspace files under `/souz/workspace/attachments/` are ordinary user data. Preparing the same available file again renews the copy's 24-hour lifetime.

The backend checks expired copies every minute. Queued, running, or cancelling executions owned by a live backend protect the owner's copies. Executions waiting for a choice keep their protection across backend restarts until they resume or are cancelled. Copies survive Docker restarts on the same host volume. Later turns can use paths while they exist or prepare a new copy while the original is available in S3. S3 has its own retention policy.

Each owner can have up to 128 managed copies and 512 MiB of prepared bytes on the volume. Expired copies still count when cleanup is deferred. When the limit is reached, preparation returns `attachment_workspace_capacity_exceeded`. Capacity rejections and cleanup failures produce safe warnings. Debug logs include tracked files, reserved bytes and removals.

The Docker host volume must support atomic file operations, hard links and process file locks. Attachment-enabled Docker runtimes use a separate container name and retain the existing workspace bind mount. The previous container can be retired after its processes are no longer needed. [Workspace lifecycle](../src/main/kotlin/ru/souz/backend/attachments/PreparedAttachmentWorkspace.kt)

## WebSocket transport

Resolve the receipt before importing uploads so accepted retries survive expiry and storage outages. Revalidate ownership and availability under row locks before committing input. Follow-up validation precedes message, device-context, and receipt writes. Publish input to the runtime only after the message commits. [Submit handling](../src/main/kotlin/ru/souz/backend/client/PublicClientService.kt) · [Commit validation](../src/main/kotlin/ru/souz/backend/storage/postgres/MessageAttachmentValidation.kt)

Commit the reply descriptor snapshot with the assistant message, session, and execution status while holding attachment row locks. Drop unavailable reply files and retain the answer. Build terminal events from the saved snapshot. Persist descriptors before publishing terminal events or channel pushes so replay survives file cleanup. File forwarding is limited to public-client channels. [Reply commit](../src/main/kotlin/ru/souz/backend/storage/postgres/PostgresAgentExecutionRepository.kt) · [Channel delivery](../src/main/kotlin/ru/souz/backend/channels/ChannelDeliveryService.kt) · [Public attachment contract](../../docs/public-souz-contract/README.md#attachments)

## History and persistence

Keep references structured in history. Compaction carries a bounded set of recent references forward and preserves the active exchange. Resume reply selection only for a matching non-null execution ID. Replace the saved selection with the resulting selection so removals survive. [Compaction](../../agent/src/main/kotlin/ru/souz/agent/nodes/NodesSummarization.kt) · [Session restore](../src/main/kotlin/ru/souz/backend/agent/runtime/conversation/BackendConversationRuntime.kt)

Session schema 2 reads schema 1. Omit empty attachment fields for text-only compatibility. Rollback requires a release that can decode any stored file references. [Session schema](../src/main/kotlin/ru/souz/backend/agent/session/AgentConversationSession.kt)

## Verification

For runtime changes, run `./gradlew :backend:test` with Docker. Cover [expiry, retry, and replay](../src/test/kotlin/ru/souz/backend/e2e/BackendPublicAttachmentsE2eTest.kt) and [selection and sandbox isolation](../src/test/kotlin/ru/souz/backend/e2e/BackendAttachmentContractsE2eTest.kt).

Build the speech sandbox with `./gradlew :sharedLogic:buildRuntimeSandboxImage`. Run `SOUZ_TEST_DOCKER=1 ./gradlew :backend:test --tests "*BackendVoiceAttachmentsE2eTest"` to exercise public voice input through FFmpeg, PostgreSQL and MinIO with stubbed speech providers.
