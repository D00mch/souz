# Microsoft account integration on Windows

Mail tools use Microsoft Graph Outlook endpoints for a signed-in Outlook.com or Microsoft 365 mailbox. Setup does not require a local Outlook installation. Drafts are saved in the mailbox and are available in Outlook. A tool can request an exact preview for the existing Telegram owner approval flow. Approval is single-use and tied to the signed-in account connection. The send operation submits the same immutable MIME payload to Graph. HTTP 202 means that Outlook accepted the message for delivery.

Set `SOUZ_MICROSOFT_CLIENT_ID` to the public application ID assigned to Souz in Microsoft Entra. Register `http://localhost/souz-microsoft` as the Mobile and desktop applications redirect URI. Enable personal Microsoft accounts and work or school accounts as appropriate. The desktop client uses authorization code with PKCE and delegates `User.Read`, `Mail.ReadWrite`, `Mail.Send`, and `Calendars.ReadWrite` to the signed-in user. Tenant policy may require administrator consent. No client secret is used by the desktop app.

Select **Connect Microsoft account** under **Settings → General** to sign in using the default browser. Select **Disconnect Microsoft account** to remove the local session. Refresh credentials are protected with Windows DPAPI under the current Windows user. The local OAuth callback listens only on loopback and closes on completion, cancellation, or timeout. Normal tools never initiate interactive sign-in.

Calendar tools use the same Microsoft account. Settings lists calendars with unique names and tools also accept calendar IDs. Event listing uses local midnight-to-midnight bounds, including clock changes and recurring occurrences. Deletion targets one event ID and uses the desktop permission broker. Calendar access never opens Outlook.

Use a separate fixture account for live verification. Verify the signed-in mailbox, inbox reads, draft visibility in Outlook and an owner-approved send between test addresses.
