// End-to-end protocol test. Run against a local `wrangler dev` (default) or a deployed Worker:
//   SOCIAL_URL=https://convx-social.<you>.workers.dev node test-social.mjs
// Registration is throttled to 10 per hour per IP, so a local run should start from fresh state
// (rm -rf .wrangler/state) and a deployed one should not be re-run in a loop.
import WebSocket from 'ws';

const BASE = process.env.SOCIAL_URL ?? 'http://localhost:8799';
const WS_BASE = BASE.replace(/^http/, 'ws');
let passed = 0;
let failed = 0;

function check(name, condition, detail = '') {
  if (condition) {
    passed++;
    console.log(`  ok   ${name}`);
  } else {
    failed++;
    console.log(`  FAIL ${name} ${detail}`);
  }
}

async function api(user, method, path, body) {
  const res = await fetch(BASE + path, {
    method,
    headers: { 'content-type': 'application/json', ...(user?.token ? { Authorization: `Bearer ${user.token}` } : {}) },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  let data = null;
  try {
    data = await res.json();
  } catch {}
  return { status: res.status, data };
}

async function register(name) {
  const { status, data } = await api(null, 'POST', '/api/register', { displayName: name });
  if (status !== 201) throw new Error(`register ${name} -> ${status} ${JSON.stringify(data)}`);
  return { name, ...data, events: [] };
}

function listen(user, path = '/ws') {
  return new Promise((resolve, reject) => {
    const socket = new WebSocket(WS_BASE + path, { headers: { Authorization: `Bearer ${user.token}` } });
    const connection = { socket, events: [] };
    socket.on('message', (raw) => connection.events.push(JSON.parse(raw.toString())));
    socket.on('open', () => resolve(connection));
    socket.on('error', reject);
    socket.on('unexpected-response', (_req, res) => reject(new Error(`ws ${path} refused: ${res.statusCode}`)));
  });
}

async function until(connection, predicate, timeoutMs = 4000) {
  const started = Date.now();
  while (Date.now() - started < timeoutMs) {
    const hit = connection.events.find(predicate);
    if (hit) return hit;
    await new Promise((r) => setTimeout(r, 25));
  }
  return null;
}

const sync = async (user) => (await api(user, 'GET', '/api/sync')).data;

console.log('registration and auth');
const alice = await register('Alice');
const bob = await register('Bob');
const carol = await register('Carol');
const dave = await register('Dave');
check('friend code is 8 chars from the safe alphabet', /^[ABCDEFGHJKMNPQRSTUVWXYZ23456789]{8}$/.test(alice.friendCode), alice.friendCode);
check('codes are unique', new Set([alice, bob, carol, dave].map((u) => u.friendCode)).size === 4);
check('no token -> 401', (await api(null, 'GET', '/api/sync')).status === 401);
check('wrong secret -> 401', (await api({ token: `${alice.userId}.${'0'.repeat(48)}` }, 'GET', '/api/sync')).status === 401);
check('unknown user id -> 401', (await api({ token: `${crypto.randomUUID()}.${'a'.repeat(48)}` }, 'GET', '/api/sync')).status === 401);
check('internal routes are not reachable', (await api(alice, 'POST', '/internal/init', {})).status === 404);
let first = await sync(alice);
check('fresh account is empty', first.friends.length === 0 && first.incoming.length === 0 && first.me.name === 'Alice');

console.log('friend requests');
const bobWs = await listen(bob);
check('socket says hello', !!(await until(bobWs, (e) => e.type === 'hello')));
const aliceWs = await listen(alice);
const typed = `${bob.friendCode.slice(0, 4).toLowerCase()}-${bob.friendCode.slice(4).toLowerCase()}`;
check('malformed code -> 400', (await api(alice, 'POST', '/api/friends/request', { friendCode: 'abc' })).status === 400);
check('unknown code -> 404', (await api(alice, 'POST', '/api/friends/request', { friendCode: 'AAAAAAAA' })).status === 404);
check('own code -> 400', (await api(alice, 'POST', '/api/friends/request', { friendCode: alice.friendCode })).data?.error === 'self');
const sent = await api(alice, 'POST', '/api/friends/request', { friendCode: typed });
check('request by lowercase, dashed code works', sent.status === 200 && sent.data.status === 'requested', JSON.stringify(sent));
const pushed = await until(bobWs, (e) => e.type === 'friend_request');
check('bob is told live', pushed?.from?.name === 'Alice');
check('duplicate request -> 409', (await api(alice, 'POST', '/api/friends/request', { friendCode: bob.friendCode })).status === 409);
check('alice sees it outgoing', (await sync(alice)).outgoing.some((r) => r.id === bob.userId));
check('bob sees it incoming', (await sync(bob)).incoming.some((r) => r.id === alice.userId));

console.log('decline and cancel');
await api(dave, 'POST', '/api/friends/request', { friendCode: alice.friendCode });
check('a request from dave reaches alice', (await sync(alice)).incoming.length === 1);
await api(alice, 'POST', '/api/friends/decline', { id: dave.userId });
check('decline clears both sides', (await sync(alice)).incoming.length === 0 && (await sync(dave)).outgoing.length === 0);
await api(dave, 'POST', '/api/friends/request', { friendCode: alice.friendCode });
await api(dave, 'POST', '/api/friends/cancel', { id: alice.userId });
check('cancel clears both sides', (await sync(alice)).incoming.length === 0 && (await sync(dave)).outgoing.length === 0);
check('accepting a missing request -> 404', (await api(alice, 'POST', '/api/friends/accept', { id: dave.userId })).status === 404);

console.log('accept');
const accepted = await api(bob, 'POST', '/api/friends/accept', { id: alice.userId });
check('accept ok', accepted.status === 200 && accepted.data.status === 'accepted', JSON.stringify(accepted));
check('alice is told live', !!(await until(aliceWs, (e) => e.type === 'friend_accepted' && e.friend.id === bob.userId)));
const aliceView = await sync(alice);
const bobView = await sync(bob);
check('both are friends', aliceView.friends[0]?.id === bob.userId && bobView.friends[0]?.id === alice.userId);
check('presence is carried at accept time', aliceView.friends[0].online === true && bobView.friends[0].online === true);
check('requests are cleared', aliceView.outgoing.length === 0 && bobView.incoming.length === 0);
check('already friends -> 409', (await api(alice, 'POST', '/api/friends/request', { friendCode: bob.friendCode })).status === 409);

console.log('invites (join a party without typing a code)');
const invite = await api(alice, 'POST', '/api/invites', { friendId: bob.userId, code: 'abc-234', server: 'https://party.example.com' });
check('invite sent and delivered live', invite.status === 200 && invite.data.delivered === true, JSON.stringify(invite));
const inviteEvent = await until(bobWs, (e) => e.type === 'invite');
check('bob gets code + server', inviteEvent?.invite.code === 'ABC234' && inviteEvent.invite.server === 'https://party.example.com' && inviteEvent.invite.fromName === 'Alice', JSON.stringify(inviteEvent));
check('second invite right away is throttled', (await api(alice, 'POST', '/api/invites', { friendId: bob.userId, code: 'ABC234' })).status === 429);
check('invite to a non-friend -> 403', (await api(alice, 'POST', '/api/invites', { friendId: carol.userId, code: 'ABC234' })).status === 403);
check('bad code -> 400', (await api(alice, 'POST', '/api/invites', { friendId: bob.userId, code: 'x' })).status === 400);
check('https server url is kept', (await sync(bob)).invites[0]?.server === 'https://party.example.com');
await api(bob, 'POST', '/api/invites/dismiss', { id: alice.userId });
check('dismiss clears it', (await sync(bob)).invites.length === 0);

console.log('direct messages');
const sentMessage = await api(alice, 'POST', '/api/chat/send', { friendId: bob.userId, text: '  hello bob  ' });
check('send ok and trimmed', sentMessage.status === 200 && sentMessage.data.message.text === 'hello bob', JSON.stringify(sentMessage));
const live = await until(bobWs, (e) => e.type === 'message');
check('bob receives it live', live?.friendId === alice.userId && live.message.text === 'hello bob');
check('unread counted', (await sync(bob)).friends[0].unread === 1);
const history = await api(bob, 'GET', `/api/chat/history?friendId=${alice.userId}`);
check('history has it', history.data.messages.length === 1 && history.data.messages[0].sender === alice.userId);
await api(bob, 'POST', '/api/chat/read', { id: alice.userId });
check('read clears unread', (await sync(bob)).friends[0].unread === 0);
await api(bob, 'POST', '/api/chat/send', { friendId: alice.userId, text: 'x'.repeat(900) });
const afterLong = await api(alice, 'GET', `/api/chat/history?friendId=${bob.userId}&after=${sentMessage.data.message.id}`);
check('only newer messages with after=', afterLong.data.messages.length === 1);
check('long messages are cut to 500', afterLong.data.messages[0].text.length === 500);
check('empty message -> 400', (await api(alice, 'POST', '/api/chat/send', { friendId: bob.userId, text: '   ' })).status === 400);
check('stranger cannot message -> 403', (await api(carol, 'POST', '/api/chat/send', { friendId: alice.userId, text: 'hi' })).status === 403);
check('stranger cannot read -> 403', (await api(carol, 'GET', `/api/chat/history?friendId=${alice.userId}`)).status === 403);

console.log('profile changes and presence');
await api(alice, 'PATCH', '/api/me', { displayName: 'Alice B.' });
check('friend sees the new name live', !!(await until(bobWs, (e) => e.type === 'friend_updated' && e.friend.name === 'Alice B.')));
check('and in sync', (await sync(bob)).friends[0].name === 'Alice B.');
bobWs.socket.close();
const offline = await until(aliceWs, (e) => e.type === 'presence' && e.id === bob.userId && e.online === false);
check('alice sees bob go offline', !!offline);
check('sync agrees', (await sync(alice)).friends[0].online === false);
const bobWs2 = await listen(bob);
check('alice sees bob come back', !!(await until(aliceWs, (e) => e.type === 'presence' && e.id === bob.userId && e.online === true)));

console.log('invite while offline is kept');
bobWs2.socket.close();
await until(aliceWs, (e) => e.type === 'presence' && e.online === false && e.at !== 0);
await new Promise((r) => setTimeout(r, 300));
await new Promise((r) => setTimeout(r, 10_500)); // clears the per-friend invite throttle
const offlineInvite = await api(alice, 'POST', '/api/invites', { friendId: bob.userId, code: 'ZZZ999' });
check('reports not delivered live', offlineInvite.data?.delivered === false, JSON.stringify(offlineInvite));
check('but waiting in the sync', (await sync(bob)).invites.some((i) => i.code === 'ZZZ999'));

console.log('party chat (anyone with the code)');
const carolParty = await listen(carol, '/ws/party/abc234');
const posted = await api(alice, 'POST', '/api/party/ABC234/chat', { text: 'who is hosting?' });
check('post ok', posted.status === 200 && posted.data.message.name === 'Alice B.', JSON.stringify(posted));
const partyEvent = await until(carolParty, (e) => e.type === 'message');
check('carol receives it over the socket', partyEvent?.message.text === 'who is hosting?');
carolParty.socket.send(JSON.stringify({ type: 'send', text: 'me!' }));
await new Promise((r) => setTimeout(r, 300));
const partyHistory = await api(bob, 'GET', '/api/party/ABC234/chat');
check('history holds both, in order', partyHistory.data.messages.map((m) => m.text).join('|') === 'who is hosting?|me!', JSON.stringify(partyHistory.data));
check('author comes from the server, not the client', partyHistory.data.messages[1].name === 'Carol');
check('party chat needs sign-in', (await api(null, 'GET', '/api/party/ABC234/chat')).status === 401);
check('bad party code -> 400', (await api(alice, 'GET', '/api/party/x/chat')).status === 400);
carolParty.socket.close();

console.log('remove friend');
await api(dave, 'POST', '/api/friends/request', { friendCode: bob.friendCode });
const aliceWs2 = aliceWs;
const bobWs3 = await listen(bob);
await api(bob, 'POST', '/api/friends/remove', { id: alice.userId });
check('alice is told live', !!(await until(aliceWs2, (e) => e.type === 'friend_removed' && e.id === bob.userId)));
check('both lists are empty', (await sync(alice)).friends.length === 0 && (await sync(bob)).friends.length === 0);
check('chat is closed after removal', (await api(alice, 'GET', `/api/chat/history?friendId=${bob.userId}`)).status === 403);

console.log('delete account');
const gone = await api(carol, 'POST', '/api/me/delete');
check('delete ok', gone.status === 200);
check('token no longer works', (await api(carol, 'GET', '/api/sync')).status === 401);
check('friend code is released', (await api(alice, 'POST', '/api/friends/request', { friendCode: carol.friendCode })).status === 404);

aliceWs.socket.close();
bobWs3.socket.close();
console.log(`\n${passed} passed, ${failed} failed`);
process.exit(failed ? 1 : 0);
