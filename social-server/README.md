# Convx Social server

Friends, party invites and chat for Convx, as a Cloudflare Worker with SQLite-backed Durable Objects
(free plan). It does not replace the party server: parties still run on their own server. This one
only carries *who your friends are*, *"come listen with me"* invites (which are just a party code plus
the party server's address, delivered to a friend), and chat.

## Deploy

1. Create a free Cloudflare account and pick a `workers.dev` subdomain (Workers & Pages -> Overview).
2. Either run `npm ci && npx wrangler deploy` here, or use the **Deploy friends server** GitHub
   workflow after adding the `CLOUDFLARE_API_TOKEN` and `CLOUDFLARE_ACCOUNT_ID` secrets.
3. The log prints `https://convx-social.<your-subdomain>.workers.dev`. In the app, open
   Party -> Friends and paste that address. To skip that step, set `DEFAULT_SERVER` in `SocialManager.kt`.

## How it works

- **Identity is anonymous.** `POST /api/register` returns a user id, a secret and an 8-character friend
  code. The app sends `Authorization: Bearer <userId>.<secret>`; only a hash of the secret is stored.
- **One Durable Object per person** holds their friends, requests, invites and live sockets. When
  something about someone changes (name, online/offline), their object tells each friend's object.
  `MAX_FRIENDS` (40) keeps that fan-out inside the free plan's 50-subrequest limit.
- **One object per chat channel** keeps the last 200 messages (`dm:<a>:<b>`, `party:<CODE>`).
- **One directory object** maps friend codes to users and throttles sign-ups (10 per hour per IP).

### API (all JSON; errors are `{ "error": "<code>", "message": "..." }`)

| Route | Purpose |
| --- | --- |
| `POST /api/register` | `{displayName, avatarUrl?}` -> `{userId, token, friendCode}` |
| `GET /api/sync` | Me, friends (with online + unread), requests, pending invites |
| `PATCH /api/me`, `POST /api/me/delete` | Rename / delete the account |
| `POST /api/friends/{request,accept,decline,cancel,remove}` | Friend graph |
| `POST /api/invites`, `POST /api/invites/dismiss` | `{friendId, code, server}` |
| `POST /api/chat/send`, `GET /api/chat/history`, `POST /api/chat/read` | Direct messages |
| `GET/POST /api/party/:code/chat`, `GET /ws/party/:code` | Party chat |
| `GET /ws` | Live events: `friend_request`, `friend_accepted`, `friend_removed`, `friend_updated`, `presence`, `invite`, `message` |

## Know the limits

- **No push notifications.** Invites and messages arrive live while the app is open; otherwise they wait
  (invites for 30 minutes, messages in history) and show up the next time the app connects.
- **Party chat is open to anyone with the party code** and a friends account, the same trust model as
  the party itself. Its history is wiped a day after the last message.
- It stores display names, avatar URLs, the friend graph and recent messages. Messages are not end-to-end
  encrypted; the operator of the Worker (you) can read them.

## Test

    npm ci
    rm -rf .wrangler/state && npx wrangler dev --port 8799 --local &
    node test-social.mjs          # or SOCIAL_URL=https://... node test-social.mjs

The suite drives two to four real WebSocket clients through registration, requests, invites, direct
messages, presence, party chat, removal and account deletion.
