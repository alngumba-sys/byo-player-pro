// First-party relay for the web app at /app/.
//
// A browser on an https page cannot fetch an http:// provider (mixed content), and most providers
// send no CORS headers, so the web app could not load a playlist directly. It used to hand the
// playlist address, which contains the customer's provider username and password, to public CORS
// proxies run by strangers. This relay is ours: it forwards one GET and streams the answer back.
//
// Nothing is logged or stored here. Only this site's own pages may use it, so it is not an open
// proxy for the rest of the internet.

const PRIVATE = [/^localhost$/i, /\.local$/i, /\.internal$/i, /^127\./, /^10\./, /^192\.168\./, /^169\.254\./,
  /^172\.(1[6-9]|2\d|3[01])\./, /^0\./, /^\[?::1\]?$/, /^\[?f[cd][0-9a-f]{2}:/i];

export default async function relay(request) {
  if (request.method !== 'GET') return new Response('GET only', { status: 405 });
  const here = new URL(request.url);

  // Same-site callers only. A browser sends Sec-Fetch-Site on every request; the Referer check
  // covers the older TV browsers that do not.
  const sfs = request.headers.get('sec-fetch-site');
  const ref = request.headers.get('referer') || '';
  if (!(sfs === 'same-origin' || ref.indexOf(here.origin + '/') === 0)) return new Response('Not allowed', { status: 403 });

  let target;
  try { target = new URL(here.searchParams.get('url') || ''); } catch (e) { return new Response('Bad url', { status: 400 }); }
  if (target.protocol !== 'http:' && target.protocol !== 'https:') return new Response('Bad url', { status: 400 });
  const host = target.hostname;
  if (host === here.hostname || PRIVATE.some((re) => re.test(host))) return new Response('Bad url', { status: 400 });

  let up;
  try {
    up = await fetch(target.toString(), { method: 'GET', redirect: 'follow',
      headers: { 'user-agent': 'VLC/3.0.20 LibVLC/3.0.20', accept: '*/*' } });
  } catch (e) {
    return new Response('Upstream unreachable', { status: 502 });
  }
  const headers = new Headers();
  headers.set('content-type', up.headers.get('content-type') || 'text/plain; charset=utf-8');
  headers.set('cache-control', 'no-store');
  // The body is streamed straight through, so a large playlist never sits in memory here.
  return new Response(up.body, { status: up.status, headers });
}

export const config = { path: '/relay' };
