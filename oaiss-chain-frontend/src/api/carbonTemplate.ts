/**
 * ==============================================================================
 * 【API 模块】：碳核算填报模板下载与 Excel 导入预览 (Carbon Template API)
 * 【对应后端】：com.oaiss.chain.controller.CarbonController (/carbon/templates, /carbon/reports/import)
 * 【主要服务页面】：
 *   - 碳核算填报: views/enterprise/CarbonUpload.vue (/enterprise/carbon/upload)
 * ==============================================================================
 */
import request from './request'
import {
  TEMPLATE_MAX_FILE_SIZE,
  type TemplatePreviewResponse,
  type TemplateType,
} from '../types/carbonTemplate'

/**
 * 【业务功能】：下载 GB/T 32150-2015 国标参数填报模板（发电 25 参 / 电网 9 参）
 * 【对应前端页面】：CarbonUpload.vue「排放数据」区域 -> 导出模板下拉
 * 【界面触发操作】：选择「发电企业（25 参）」或「电网企业（9 参）」
 * 【后端对应端点】：CarbonController -> GET /carbon/templates/{type}
 *
 * 注意：必须经 request 实例（请求拦截器负责注入 JWT）；响应拦截器对
 * `responseType === 'blob'` 已直通返回 Blob，不能自己绕开 request。
 */
export function downloadTemplate(type: TemplateType): Promise<Blob> {
  return request.get(`/carbon/templates/${type}`, { responseType: 'blob' })
}

/**
 * 【业务功能】：上传填好的 Excel 模板，后端解析、逐单元格校验并自动算出排放量
 * 【对应前端页面】：CarbonUpload.vue「排放数据」区域 -> 导入数据
 * 【界面触发操作】：选择 .xlsx 文件后自动上传并弹出预览
 * 【后端对应端点】：CarbonController -> POST /carbon/reports/import
 *
 * `valid=false` 是业务结果（HTTP 200）：调用方拿到的仍是正常响应，
 * 应渲染 `errors` 而非当成网络失败。
 */
export function importTemplate(file: File): Promise<TemplatePreviewResponse> {
  if (!file) return Promise.reject(new Error('请选择文件'))
  // 独立的 5MB 常量：不复用 api/file.ts 的 50MB（附件路径），与前/后端真实约束一致
  if (file.size > TEMPLATE_MAX_FILE_SIZE) {
    return Promise.reject(new Error('文件大小不能超过5MB'))
  }

  const formData = new FormData()
  formData.append('file', file)
  return request.post('/carbon/reports/import', formData, {
    headers: { 'Content-Type': 'multipart/form-data' },
  })
}