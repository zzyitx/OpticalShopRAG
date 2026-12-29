export const inviteChannelConfig = {
  officialAccountName: '沉默王二',
  replyKeywords: ['聪明'],
  qrCodeImageUrl: 'https://cdn.tobebetterjavaer.com/paicoding/image-a3b05190f61e4fd0b376489336e31c14.jpg'
} as const;

export function buildInviteCodeShareMessage(shareLink: string, inviteCode: string) {
  return [
    '派聪明正在内测，欢迎来体验。',
    `邀请码：${inviteCode}`,
    `注册链接：${shareLink}`,
    '',
    `如果邀请码失效，或者想帮朋友再领取一个，也可以关注公众号【${inviteChannelConfig.officialAccountName}】`,
    `后台回复【${inviteChannelConfig.replyKeywords.join('】、【')}】即可获取最新邀请码。`
  ].join('\n');
}
