import { useState } from 'react'
import { Alert, Card, Select, Space, Typography } from 'antd'
import { get, RouteForm } from '../api'
import { t } from '../i18n'
import { useLoad } from '../util'
import { DraftTester } from './RoutesEditor'

interface Resp {
  routes: { name: string; route: RouteForm }[]
}

/** 用已保存的白名单测试：某个方法 + 路径会不会被放行，命中了哪条规则；也可以从 Mac 实际请求一次。 */
export default function RuleTester() {
  const { data, error } = useLoad<Resp>(() => get('routes'), [])
  const [route, setRoute] = useState<string | undefined>()
  const selected = route ?? data?.routes[0]?.name
  return (
    <Card title={t('Rule tester', '规则测试')}>
      {error && <Alert type="error" title={error} showIcon style={{ marginBottom: 12 }} />}
      <Typography.Paragraph type="secondary">
        {t('Check whether a request would be allowed or denied by the current whitelist, and which rule decides it. Enter the original path on the platform (without /proxy/<route>); a query string is fine. "Connectivity test" sends one real request from this Mac to the platform (GET / HEAD only, the response body is not shown) to troubleshoot DNS, certificate and authentication problems.',
          '用当前生效的白名单判断一个请求会被放行还是拒绝，以及命中了哪条规则。路径填平台上的原始路径（不含 /proxy/路由名），可以带查询串。「连通性测试」会从这台 Mac 实际请求一次平台（只支持 GET / HEAD，不显示响应内容），用来排查 DNS、证书、认证问题。')}
      </Typography.Paragraph>
      <Space orientation="vertical" style={{ width: '100%' }}>
        <Select style={{ width: 320 }} value={selected} onChange={setRoute} placeholder={t('Select a route', '选择路由')}
          options={(data?.routes ?? []).map((r) => ({ value: r.name, label: `${r.name}  ${r.route.baseUrl}` }))} />
        {selected && <DraftTester key={selected} fixedRoute={selected} />}
      </Space>
    </Card>
  )
}
