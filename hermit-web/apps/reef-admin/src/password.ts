import type { FormItemRule } from 'element-plus'

/** 服务端用 bcrypt 存口令，只认前 72 个 UTF-8 字节，超过的口令会被 Bean 校验拒掉。 */
export const PASSWORD_MAX_BYTES = 72

export const PASSWORD_TOO_LONG = `密码不能超过 ${PASSWORD_MAX_BYTES} 字节`

const encoder = new TextEncoder()

export function passwordTooLong(value: string): boolean {
  return encoder.encode(value).length > PASSWORD_MAX_BYTES
}

export const passwordMaxBytesRule: FormItemRule = {
  validator: (_rule, value: string, callback) =>
    !value || !passwordTooLong(value)
      ? callback()
      : callback(new Error(PASSWORD_TOO_LONG)),
  trigger: 'blur',
}
