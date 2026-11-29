import { useCallback, useContext, useEffect, useMemo, useState } from 'react'
import { Alert, Button, Card, Input, Layout, Menu, Space, Spin, Tag, Typography } from 'antd'
import {
  AuditOutlined,
  DashboardOutlined,
  ExperimentOutlined,
  HistoryOutlined,
  LogoutOutlined,
  MessageOutlined,
  SafetyOutlined,
  TeamOutlined,
} from '@ant-design/icons'
import { ApiError, get, getToken, Me, setToken, setUnauthorizedHandler } from './api'
import { errText } from './util'
import { LangContext, LangSwitch, t } from './i18n'
import Overview from './pages/Overview'
import Messages from './pages/Messages'
import Audit from './pages/Audit'
import RoutesView from './pages/RoutesView'
import Callers from './pages/Callers'
import RoutesEditor from './pages/RoutesEditor'
import RuleTester from './pages/RuleTester'
import History from './pages/History'

type PageKey = 'overview' | 'messages' | 'audit' | 'routes' | 'callers' | 'tester' | 'history'

const PAGE_KEY = 'relay-admin-page'

export default function App() {
  const { lang } = useContext(LangContext)
  const [me, setMe] = useState<Me | null>(null)
  const [checking, setChecking] = useState(true)
  const [loginError, setLoginError] = useState<string | null>(null)
  const [page, setPage] = useState<PageKey>(() => {
    try {
      return (sessionStorage.getItem(PAGE_KEY) as PageKey) || 'overview'
    } catch {
      return 'overview'
    }
  })

  const loadMe = useCallback(async () => {
    setChecking(true)
    try {
      setMe(await get<Me>('me'))
      setLoginError(null)
    } catch (e) {
      setMe(null)
      if (e instanceof ApiError && e.status === 401) {
        setLoginError(getToken() ? t('The token is wrong or no longer valid', '令牌不正确或已失效') : null)
        setToken(null)
      } else {
        setLoginError(errText(e))
      }
    } finally {
      setChecking(false)
    }
  }, [])

  useEffect(() => {
    setUnauthorizedHandler(() => {
      setToken(null)
      setMe(null)
      setLoginError(t('Your session has expired, please enter the token again', '登录已失效，请重新输入令牌'))
    })
    loadMe()
  }, [loadMe])

  useEffect(() => {
    try {
      sessionStorage.setItem(PAGE_KEY, page)
    } catch {
      // ignore
    }
  }, [page])

  const menu = useMemo(() => {
    if (!me) return []
    const common = [{ key: 'overview', icon: <DashboardOutlined />, label: t('Overview', '总览') }]
    if (me.mode === 'server') {
      return [
        ...common,
        { key: 'messages', icon: <MessageOutlined />, label: t('Teams messages', 'Teams 消息') },
        { key: 'audit', icon: <AuditOutlined />, label: t('Proxy audit', '转发审计') },
        { key: 'routes', icon: <SafetyOutlined />, label: t('Mac whitelist (read-only)', 'Mac 白名单（只读）') },
        { key: 'callers', icon: <TeamOutlined />, label: t('Callers', '调用方') },
        { key: 'history', icon: <HistoryOutlined />, label: t('Change history', '变更记录') },
      ]
    }
    return [
      ...common,
      { key: 'routes', icon: <SafetyOutlined />, label: t('Whitelist', '白名单') },
      { key: 'tester', icon: <ExperimentOutlined />, label: t('Rule tester', '规则测试') },
      { key: 'audit', icon: <AuditOutlined />, label: t('Proxy audit', '转发审计') },
      { key: 'history', icon: <HistoryOutlined />, label: t('Change history', '变更记录') },
    ]
  }, [me, lang])

  if (checking && !me) {
    return (
      <div style={{ height: '100vh', display: 'grid', placeItems: 'center' }}>
        <Spin />
      </div>
    )
  }
  if (!me) {
    return <Login error={loginError} onLogin={(tok) => { setToken(tok); loadMe() }} />
  }

  const valid = menu.some((m) => m.key === page) ? page : 'overview'
  const canWrite = me.role === 'admin'

  return (
    <Layout style={{ minHeight: '100vh' }}>
      <Layout.Sider breakpoint="lg" collapsedWidth={0} theme="light" width={220}>
        <div style={{ padding: '16px 20px', fontWeight: 600, fontSize: 16 }}>
          {t('Relay admin', 'Relay 管理')}
          <div style={{ marginTop: 4 }}>
            {me.mode === 'server'
              ? <Tag color="blue">Linux server</Tag>
              : <Tag color="purple">{t('Mac agent local console', 'Mac agent 本机控制台')}</Tag>}
          </div>
        </div>
        <Menu mode="inline" selectedKeys={[valid]} items={menu} onClick={(e) => setPage(e.key as PageKey)} />
      </Layout.Sider>
      <Layout>
        <Layout.Header style={{ background: '#fff', padding: '0 20px', display: 'flex', justifyContent: 'flex-end', alignItems: 'center' }}>
          <Space>
            <LangSwitch />
            <Typography.Text type="secondary">relay {me.version}</Typography.Text>
            <Typography.Text>{me.name}</Typography.Text>
            <Tag color={canWrite ? 'green' : 'default'}>{canWrite ? t('Can edit', '可修改') : t('Read-only', '只读')}</Tag>
            <Button size="small" icon={<LogoutOutlined />} onClick={() => { setToken(null); setMe(null) }}>
              {t('Log out', '退出')}
            </Button>
          </Space>
        </Layout.Header>
        <Layout.Content style={{ padding: 20 }}>
          {valid === 'overview' && <Overview mode={me.mode} />}
          {valid === 'messages' && <Messages />}
          {valid === 'audit' && <Audit mode={me.mode} />}
          {valid === 'routes' && me.mode === 'server' && <RoutesView />}
          {valid === 'routes' && me.mode === 'agent' && <RoutesEditor />}
          {valid === 'callers' && <Callers canWrite={canWrite} />}
          {valid === 'tester' && <RuleTester />}
          {valid === 'history' && <History mode={me.mode} canWrite={canWrite} />}
        </Layout.Content>
      </Layout>
    </Layout>
  )
}

function Login({ error, onLogin }: { error: string | null; onLogin: (token: string) => void }) {
  const [token, setTok] = useState('')
  return (
    <div style={{ minHeight: '100vh', display: 'grid', placeItems: 'center', background: '#f5f5f5', padding: 16 }}>
      <Card title={t('Relay admin', 'Relay 管理')} extra={<LangSwitch />} style={{ width: 440, maxWidth: '100%' }}>
        <Space orientation="vertical" style={{ width: '100%' }}>
          {error && <Alert type="error" title={error} showIcon />}
          <Typography.Paragraph type="secondary" style={{ marginBottom: 0 }}>
            {t('Linux server: enter your admin token (relay.server.admin.users in server.yml).',
              'Linux server：输入管理员令牌（server.yml 的 relay.server.admin.users）。')}
            <br />
            {t('Mac local console: run ', 'Mac 本机控制台：在 Mac 上运行 ')}
            <Typography.Text code>~/relay/bin/agent.sh console</Typography.Text>
            {t(' on the Mac to open it.', ' 自动打开。')}
          </Typography.Paragraph>
          <Input.Password
            placeholder={t('Token', '令牌')}
            value={token}
            onChange={(e) => setTok(e.target.value)}
            onPressEnter={() => token.trim() && onLogin(token.trim())}
            autoFocus
          />
          <Button type="primary" block disabled={!token.trim()} onClick={() => onLogin(token.trim())}>
            {t('Log in', '登录')}
          </Button>
        </Space>
      </Card>
    </div>
  )
}
