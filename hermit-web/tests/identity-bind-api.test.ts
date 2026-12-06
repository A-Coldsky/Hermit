import { afterEach, describe, expect, it, vi } from 'vitest'
import { api } from '../apps/crab-console/src/api'

function json(data: unknown, status = 200): Response {
  return new Response(JSON.stringify({ success: status < 400, data, error: null, traceId: null }), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('身份绑定请求', () => {
  it('F1: 带上检查时的生效来源 expectedOrigin，不传时保持原来的请求体', async () => {
    const calls: { url: string; init?: RequestInit }[] = []
    vi.stubGlobal(
      'fetch',
      vi.fn(async (url: RequestInfo | URL, init?: RequestInit) => {
        calls.push({ url: String(url), init })
        return json({ allowed: true, problem: null, peers: [], warnings: [] })
      }),
    )
    await api.bindIdentityMember('id-1', 'oa', 'alice', 'LOCAL')
    await api.bindIdentityMember('id-1', 'oa', 'alice')
    expect(calls.map((c) => [c.init?.method, c.url])).toEqual([
      ['POST', '/console/api/identities/id-1/members'],
      ['POST', '/console/api/identities/id-1/members'],
    ])
    expect(JSON.parse(String(calls[0].init?.body))).toEqual({ conch: 'oa', account: 'alice', confirm: true, expectedOrigin: 'LOCAL' })
    expect(JSON.parse(String(calls[1].init?.body))).toEqual({ conch: 'oa', account: 'alice', confirm: true })
  })
})
