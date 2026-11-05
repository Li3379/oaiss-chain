import { beforeEach, describe, expect, it, vi } from 'vitest'

const requestMocks = vi.hoisted(() => ({
  postMock: vi.fn(),
  getMock: vi.fn(),
}))

vi.mock('../request', () => ({
  default: {
    post: requestMocks.postMock,
    get: requestMocks.getMock,
  },
}))

import { downloadTemplate, importTemplate } from '../carbonTemplate'

describe('carbon template api contract', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    requestMocks.postMock.mockResolvedValue({})
    requestMocks.getMock.mockResolvedValue(new Blob(['x']))
  })

  it('下载发电模板：URL 与 blob 响应类型', async () => {
    await downloadTemplate('POWGEN_25')
    expect(requestMocks.getMock).toHaveBeenCalledTimes(1)
    expect(requestMocks.getMock).toHaveBeenCalledWith('/carbon/templates/POWGEN_25', {
      responseType: 'blob',
    })
  })

  it('下载电网模板：URL 正确', async () => {
    await downloadTemplate('POWERGRID_9')
    expect(requestMocks.getMock).toHaveBeenCalledWith('/carbon/templates/POWERGRID_9', {
      responseType: 'blob',
    })
  })

  it('上传模板：FormData 携带文件且使用 multipart 头', async () => {
    const file = new File(['data'], 'template.xlsx', {
      type: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
    })

    await importTemplate(file)

    expect(requestMocks.postMock).toHaveBeenCalledTimes(1)
    const [url, body, config] = requestMocks.postMock.mock.calls[0]
    expect(url).toBe('/carbon/reports/import')
    expect(body).toBeInstanceOf(FormData)
    expect((body as FormData).get('file')).toBe(file)
    expect(config.headers['Content-Type']).toBe('multipart/form-data')
  })

  it('超过 5MB 的文件在预检阶段被拒绝，不发起请求', async () => {
    const big = new File([new Uint8Array(6 * 1024 * 1024)], 'big.xlsx')

    await expect(importTemplate(big)).rejects.toThrow('5MB')
    expect(requestMocks.postMock).not.toHaveBeenCalled()
  })

  it('空文件直接拒绝', async () => {
    await expect(importTemplate(null as unknown as File)).rejects.toThrow('请选择文件')
    expect(requestMocks.postMock).not.toHaveBeenCalled()
  })
})