/**
 * ==============================================================================
 * 【API 模块】：人机安全图形验证 (Captcha API)
 * 【对应后端】：com.oaiss.chain.controller.CaptchaController (/captcha)
 * 【主要服务页面】：
 *   - 登录页面: views/Login.vue (/login)
 * ==============================================================================
 */
import request from './request'
import type { CaptchaResponse } from '../types'

/**
 * 【业务功能】：生成防暴力破解图形验证码（包含Base64图片与缓存Key）
 * 【对应前端页面】：Login.vue (/login)
 * 【界面触发操作】：进入登录页自动加载，或用户点击验证码图片重新刷新获取
 * 【后端对应端点】：CaptchaController -> GET /captcha/generate
 */
export function generateCaptcha(): Promise<CaptchaResponse> {
  return request.get('/captcha/generate')
}

/**
 * 【业务功能】：服务端校验用户输入的图形验证码是否正确
 * 【对应前端页面】：Login.vue (/login)
 * 【界面触发操作】：表单提交时前置调用，或登录接口内部联动校验
 * 【后端对应端点】：CaptchaController -> POST /captcha/verify
 */
export function verifyCaptcha(data: { captchaKey: string; captchaCode: string }): Promise<boolean> {
  if (!data?.captchaKey) return Promise.reject(new Error('Captcha key is required'))
  if (!data?.captchaCode) return Promise.reject(new Error('Captcha code is required'))
  return request.post('/captcha/verify', data)
}
