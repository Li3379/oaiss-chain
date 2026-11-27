import fs from 'node:fs'
import path from 'node:path'
import crypto from 'node:crypto'
import type { Page } from '@playwright/test'

const BASE_URL = process.env.BASE_URL || 'http://localhost:5173'

function getJwtSecret(): string {
  const envPath = path.resolve(process.cwd(), '../.env')
  if (fs.existsSync(envPath)) {
    const content = fs.readFileSync(envPath, 'utf-8')
    for (const line of content.split('\n')) {
      if (line.startsWith('JWT_SECRET=')) {
        return line.substring('JWT_SECRET='.length).trim()
      }
    }
  }
  return process.env.JWT_SECRET || 'Oa1ss2026Pr0dS3cur3JwtK3yF0rHmacSha256S1gn1ngD0ck3r'
}

function base64url(str: string): string {
  return Buffer.from(str)
    .toString('base64')
    .replace(/=/g, '')
    .replace(/\+/g, '-')
    .replace(/\//g, '_')
}

export function generateToken(
  userId: number,
  username: string,
  roles: string[],
  userType: number,
  enterpriseId: number | null = null,
): string {
  const secret = getJwtSecret()
  const header = { alg: 'HS256', typ: 'JWT' }
  const now = Math.floor(Date.now() / 1000)
  const payload: Record<string, unknown> = {
    sub: username,
    userId,
    roles,
    userType,
    type: 'access',
    iat: now,
    exp: now + 3600 * 24,
  }
  if (enterpriseId != null) {
    payload.enterpriseId = enterpriseId
  }

  const headerB64 = base64url(JSON.stringify(header))
  const payloadB64 = base64url(JSON.stringify(payload))
  const signature = crypto
    .createHmac('sha256', secret)
    .update(`${headerB64}.${payloadB64}`)
    .digest()
  const sigB64 = signature
    .toString('base64')
    .replace(/=/g, '')
    .replace(/\+/g, '-')
    .replace(/\//g, '_')

  return `${headerB64}.${payloadB64}.${sigB64}`
}

export const USER_ROLES = {
  admin: { userId: 1, username: 'admin', roles: ['ADMIN'], userType: 4, entId: null },
  enterprise: { userId: 2, username: 'enterprise001', roles: ['ENTERPRISE'], userType: 1, entId: 1 },
  reviewer: { userId: 4, username: 'reviewer001', roles: ['REVIEWER'], userType: 2, entId: null },
  thirdParty: { userId: 5, username: 'thirdparty001', roles: ['THIRD_PARTY'], userType: 3, entId: null },
}

export async function loginAs(page: Page, roleKey: keyof typeof USER_ROLES) {
  const user = USER_ROLES[roleKey]
  const token = generateToken(user.userId, user.username, user.roles, user.userType, user.entId)
  const refreshToken = `ref_${token.slice(-16)}`

  await page.goto(BASE_URL)
  await page.evaluate(
    ({ accessToken, nextRefreshToken, role, userId }) => {
      sessionStorage.clear()
      localStorage.clear()

      localStorage.setItem('locale', 'zh-CN')
      localStorage.setItem('access_token', accessToken)
      localStorage.setItem('refresh_token', nextRefreshToken)
      localStorage.setItem('remember_me', 'true')
      localStorage.setItem('user_role', role)

      sessionStorage.setItem('access_token', accessToken)
      sessionStorage.setItem('refresh_token', nextRefreshToken)
      sessionStorage.setItem('remember_me', 'true')

      const exp = Date.now() + 24 * 3600 * 1000
      localStorage.setItem('token_expiry', String(exp))
      sessionStorage.setItem('token_expiry', String(exp))

      localStorage.setItem(`oaiss_guided_tour_done:${userId}`, '1')
      sessionStorage.setItem(`oaiss_guided_tour_done:${userId}`, '1')
      localStorage.setItem('oaiss_guided_tour_done', '1')
      sessionStorage.setItem('oaiss_guided_tour_done', '1')
    },
    {
      accessToken: token,
      nextRefreshToken: refreshToken,
      role: user.roles[0],
      userId: user.userId,
    },
  )
}
