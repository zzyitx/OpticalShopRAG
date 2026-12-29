export interface RequestInstanceState {
  /** 同一登录会话的过期请求共享一次续签。 */
  refresh?: { session: number; pending: Promise<boolean> };
  /** the request error message stack */
  errMsgStack: string[];
}
