import { beforeEach, describe, expect, it, vi } from 'vitest'

const requestMock = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
}))

vi.mock('../request', () => ({
  default: {
    get: requestMock.get,
    post: requestMock.post,
  },
}))

import { generateCaptcha, verifyCaptcha } from '../captcha'

describe('captcha api client', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    requestMock.get.mockResolvedValue({})
    requestMock.post.mockResolvedValue({})
  })

  it('loads captcha images from the generate endpoint', async () => {
    await generateCaptcha()

    expect(requestMock.get).toHaveBeenCalledWith('/captcha/generate')
  })

  it('verifies captcha with the raw backend boolean shape', async () => {
    requestMock.post.mockResolvedValueOnce(true)

    const result = await verifyCaptcha({
      captchaKey: 'captcha-key',
      captchaCode: 'ABCD',
    })

    expect(requestMock.post).toHaveBeenCalledWith('/captcha/verify', {
      captchaKey: 'captcha-key',
      captchaCode: 'ABCD',
    })
    expect(result).toBe(true)
  })
})
