import { useEffect, useRef, useState } from 'react'
import {
  Alert, App, Button, Card, Checkbox, Col, Divider, Drawer, Form, Input, InputNumber, Modal, Row, Select, Space,
  Switch, Table, Tag, Typography,
} from 'antd'
import { CopyOutlined, DeleteOutlined, EditOutlined, MinusCircleOutlined, PlusOutlined } from '@ant-design/icons'
import { Decision, del, get, post, ProbeResult, put, RouteForm, Validation } from '../api'
import { t } from '../i18n'
import { DiffView, errText, linesToList, listToLines, Mono, useLoad } from '../util'
import { PathRules } from './RoutesView'

interface Row {
  name: string
  route: RouteForm
  inflight: number
}

interface Resp {
  source: string
  managedByFile: boolean
  routes: Row[]
}

interface FormValues {
  name: string
  description?: string
  baseUrl: string
  allowMethods: string[]
  allowPaths?: string
  denyPaths?: string
  methodPaths?: Record<string, string>
  stripHeaders?: string[]
  injectHeaders?: { name: string; value: string }[]
  rewriteLocation: boolean
  rewriteBodyUrls: boolean
  responseTimeout: string
  maxRequestBody: string
  maxConcurrent: number
}

const ALL_METHODS = ['GET', 'HEAD', 'POST', 'PUT', 'PATCH', 'DELETE', 'OPTIONS']
const WRITE = ['POST', 'PUT', 'PATCH', 'DELETE']

function toForm(v: FormValues): RouteForm {
  const methodPaths: Record<string, string[]> = {}
  for (const m of v.allowMethods ?? []) {
    const lines = linesToList(v.methodPaths?.[m])
    if (WRITE.includes(m) && lines.length > 0) methodPaths[m] = lines
  }
  const inject: Record<string, string> = {}
  for (const h of v.injectHeaders ?? []) if (h?.name?.trim()) inject[h.name.trim()] = h.value ?? ''
  return {
    baseUrl: v.baseUrl?.trim(),
    allowMethods: v.allowMethods ?? [],
    allowPaths: linesToList(v.allowPaths),
    denyPaths: linesToList(v.denyPaths),
    methodPaths,
    stripHeaders: v.stripHeaders ?? [],
    injectHeaders: inject,
    rewriteLocation: v.rewriteLocation,
    rewriteBodyUrls: v.rewriteBodyUrls,
    responseTimeout: v.responseTimeout,
    maxRequestBody: v.maxRequestBody,
    maxConcurrent: v.maxConcurrent,
    description: v.description?.trim() || null,
  }
}

function fromForm(name: string, r: RouteForm): FormValues {
  const mp: Record<string, string> = {}
  Object.entries(r.methodPaths ?? {}).forEach(([m, ps]) => (mp[m] = listToLines(ps)))
  return {
    name,
    description: r.description ?? '',
    baseUrl: r.baseUrl,
    allowMethods: r.allowMethods,
    allowPaths: listToLines(r.allowPaths),
    denyPaths: listToLines(r.denyPaths),
    methodPaths: mp,
    stripHeaders: r.stripHeaders,
    injectHeaders: Object.entries(r.injectHeaders ?? {}).map(([n, v]) => ({ name: n, value: v })),
    rewriteLocation: r.rewriteLocation,
    rewriteBodyUrls: r.rewriteBodyUrls,
    responseTimeout: r.responseTimeout,
    maxRequestBody: r.maxRequestBody,
    maxConcurrent: r.maxConcurrent,
  }
}

const EMPTY: FormValues = {
  name: '', description: '', baseUrl: 'https://', allowMethods: ['GET', 'HEAD'], allowPaths: '', denyPaths: '',
  methodPaths: {}, stripHeaders: [], injectHeaders: [], rewriteLocation: true, rewriteBodyUrls: false,
  responseTimeout: '60s', maxRequestBody: '1MB', maxConcurrent: 4,
}

export default function RoutesEditor() {
  const { message, modal } = App.useApp()
  const { data, error, loading, reload } = useLoad<Resp>(() => get('routes'), [], 15_000)
  const [editing, setEditing] = useState<{ isNew: boolean; initial: FormValues } | null>(null)

  const confirmDelete = async (name: string) => {
    try {
      const p = await post<{ before: string; after: string }>('routes/preview', { name, delete: true })
      modal.confirm({
        title: t(`Delete route ${name}?`, `删除路由 ${name}？`),
        width: 760,
        content: (
          <>
            <Typography.Paragraph>
              {t('Takes effect immediately: no caller will be able to reach this platform any more. Changes to routes.yml:',
                '保存后立即生效：所有调用方都不能再访问这个平台。下面是 routes.yml 的变化：')}
            </Typography.Paragraph>
            <DiffView before={p.before} after={p.after} />
          </>
        ),
        okText: t('Delete', '删除'),
        cancelText: t('Cancel', '取消'),
        okButtonProps: { danger: true },
        onOk: async () => {
          try {
            await del(`routes/${encodeURIComponent(name)}`)
            message.success(t(`Route ${name} deleted`, `已删除路由 ${name}`))
            reload()
          } catch (e) {
            message.error(errText(e))
          }
        },
      })
    } catch (e) {
      message.error(errText(e))
    }
  }

  return (
    <Card
      title={t('Whitelist', '白名单')}
      extra={<Button type="primary" icon={<PlusOutlined />} onClick={() => setEditing({ isNew: true, initial: EMPTY })}>{t('Add route', '新增路由')}</Button>}
    >
      {error && <Alert type="error" title={error} showIcon style={{ marginBottom: 12 }} />}
      <Typography.Paragraph type="secondary">
        {t('Only the platforms and paths listed here can be reached through the Linux server. Changes take effect as soon as they are saved (no restart) and are reported to the read-only page on the server. Current source: ',
          '只有这里列出的平台和路径可以被 Linux server 转发。保存后立即生效（不需要重启），并同步给 server 的只读页面。当前来源：')}
        <Mono>{data?.source}</Mono>
        {data && !data.managedByFile && t(' (the first save creates routes.yml; after that the routes in agent.yml are ignored)',
          '（第一次保存后会写入 routes.yml，之后 agent.yml 里的 routes 不再生效）')}
      </Typography.Paragraph>
      <Table<Row>
        size="small"
        rowKey="name"
        loading={loading && !data}
        dataSource={data?.routes ?? []}
        pagination={false}
        scroll={{ x: 1150 }}
        columns={[
          { title: t('Route', '路由'), dataIndex: 'name', width: 130, render: (n: string, r) => <><b>{n}</b>{r.route.description && <div style={{ color: '#888', fontSize: 12 }}>{r.route.description}</div>}</> },
          { title: t('Platform URL', '平台地址'), width: 250, render: (_, r) => <Mono>{r.route.baseUrl}</Mono> },
          { title: t('Methods', '方法'), width: 130, render: (_, r) => r.route.allowMethods.map((m) => <Tag key={m} color={WRITE.includes(m) ? 'orange' : 'green'}>{m}</Tag>) },
          { title: t('Path rules', '路径规则'), render: (_, r) => <PathRules r={r.route} /> },
          { title: t('Injected headers', '注入的头'), width: 140, render: (_, r) => Object.keys(r.route.injectHeaders).length ? Object.keys(r.route.injectHeaders).map((h) => <Tag key={h}>{h}</Tag>) : '-' },
          { title: t('Timeout / concurrency', '超时 / 并发'), width: 120, render: (_, r) => `${r.route.responseTimeout} / ${r.route.maxConcurrent}` },
          { title: t('In flight', '进行中'), dataIndex: 'inflight', width: 80 },
          {
            title: t('Actions', '操作'), key: 'ops', width: 130, fixed: 'right', render: (_, r) => (
              <Space size={4}>
                <Button size="small" icon={<EditOutlined />} title={t('Edit', '修改')} onClick={() => setEditing({ isNew: false, initial: fromForm(r.name, r.route) })} />
                <Button size="small" icon={<CopyOutlined />} title={t('Copy as a new route', '复制为新路由')}
                  onClick={() => setEditing({ isNew: true, initial: fromForm(r.name + '-copy', r.route) })} />
                <Button size="small" danger icon={<DeleteOutlined />} title={t('Delete', '删除')} onClick={() => confirmDelete(r.name)} />
              </Space>
            ),
          },
        ]}
      />
      {editing && (
        <RouteDrawer
          isNew={editing.isNew}
          initial={editing.initial}
          existing={(data?.routes ?? []).map((r) => r.name)}
          onClose={() => setEditing(null)}
          onSaved={() => { setEditing(null); reload() }}
        />
      )}
    </Card>
  )
}

function RouteDrawer({ isNew, initial, existing, onClose, onSaved }: {
  isNew: boolean
  initial: FormValues
  existing: string[]
  onClose: () => void
  onSaved: () => void
}) {
  const { message } = App.useApp()
  const [form] = Form.useForm<FormValues>()
  const [validation, setValidation] = useState<Validation | null>(null)
  const [preview, setPreview] = useState<{ before: string; after: string; validation: Validation } | null>(null)
  const [saving, setSaving] = useState(false)
  const timer = useRef<ReturnType<typeof setTimeout> | null>(null)
  const methods = Form.useWatch('allowMethods', form) ?? initial.allowMethods

  const validate = () => {
    if (timer.current) clearTimeout(timer.current)
    timer.current = setTimeout(async () => {
      const v = form.getFieldsValue(true) as FormValues
      try {
        setValidation(await post<Validation>('routes/validate', { name: v.name, route: toForm(v) }))
      } catch (e) {
        setValidation({ errors: [errText(e)], warnings: [] })
      }
    }, 400)
  }

  useEffect(() => {
    form.setFieldsValue(initial)
    validate()
    return () => { if (timer.current) clearTimeout(timer.current) }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  const openPreview = async () => {
    try {
      await form.validateFields()
    } catch {
      return
    }
    const v = form.getFieldsValue(true) as FormValues
    try {
      setPreview(await post('routes/preview', { name: v.name, route: toForm(v) }))
    } catch (e) {
      message.error(errText(e))
    }
  }

  const save = async () => {
    const v = form.getFieldsValue(true) as FormValues
    setSaving(true)
    try {
      const r = await put<{ warnings: string[] }>(`routes/${encodeURIComponent(v.name)}`, toForm(v))
      message.success(t(`Route ${v.name} saved; effective immediately`, `已保存路由 ${v.name}，立即生效`))
      r.warnings?.forEach((w) => message.warning(w))
      setPreview(null)
      onSaved()
    } catch (e) {
      message.error(errText(e))
    } finally {
      setSaving(false)
    }
  }

  const required = { required: true, message: t('Required', '必填') }

  return (
    <Drawer
      open
      size={880}
      title={isNew ? t('Add route', '新增路由') : `${t('Edit route', '修改路由')} ${initial.name}`}
      onClose={onClose}
      destroyOnHidden
      extra={
        <Space>
          <Button onClick={onClose}>{t('Cancel', '取消')}</Button>
          <Button type="primary" onClick={openPreview} disabled={!!validation && validation.errors.length > 0}>{t('Review and save', '预览并保存')}</Button>
        </Space>
      }
    >
      <Form form={form} layout="vertical" onValuesChange={validate}>
        <Row gutter={16}>
          <Col span={8}>
            <Form.Item name="name" label={t('Route name', '路由名')} extra={t('Called as /proxy/<route name>/...', '调用地址 /proxy/<路由名>/...')} rules={[
              required,
              { pattern: /^[A-Za-z0-9_-]{1,64}$/, message: t('Letters, digits, _ and - only', '字母、数字、_ 和 -') },
              { validator: (_, v) => (isNew && existing.includes(v) ? Promise.reject(new Error(t('Already exists', '已存在'))) : Promise.resolve()) },
            ]}>
              <Input disabled={!isNew} placeholder="sonarqube" />
            </Form.Item>
          </Col>
          <Col span={16}>
            <Form.Item name="baseUrl" label={t('Platform URL (base-url)', '平台地址（base-url）')} rules={[required]}
              extra={t('May include a path prefix, e.g. https://host/jenkins; ${ENV_VAR} is allowed', '可以带路径前缀，例如 https://host/jenkins；可以写 ${环境变量}')}>
              <Input placeholder="https://sonar.internal.company.com" style={{ fontFamily: 'monospace' }} />
            </Form.Item>
          </Col>
        </Row>
        <Form.Item name="description" label={t('Description', '说明')}>
          <Input placeholder={t('e.g. used by the security dashboard to fetch issues', '例如：安全看板拉取 issue 用')} />
        </Form.Item>
        <Form.Item name="allowMethods" label={t('Allowed methods', '允许的方法')}
          extra={t('For read-only use allow only GET and HEAD. If a POST query endpoint is really needed, limit it to specific paths below.',
            '只读场景只开 GET、HEAD。确实需要的 POST 查询接口，在下面用「只能用于」限定路径。')}>
          <Checkbox.Group options={ALL_METHODS.map((m) => ({ label: m, value: m }))} />
        </Form.Item>
        {(methods ?? []).filter((m: string) => WRITE.includes(m)).map((m: string) => (
          <Form.Item key={m} name={['methodPaths', m]} label={t(`${m} only on these paths (one per line)`, `${m} 只能用于这些路径（每行一条）`)}
            extra={t('Empty = allowed on every path (you will get a warning)', '留空 = 对所有路径开放（会有警告）')}>
            <Input.TextArea autoSize={{ minRows: 2, maxRows: 6 }} placeholder="/api/tokens/authenticate" style={{ fontFamily: 'monospace' }} />
          </Form.Item>
        ))}
        <Row gutter={16}>
          <Col span={12}>
            <Form.Item name="allowPaths" label={t('Allowed paths (one per line, empty = all)', '允许的路径（每行一条，留空 = 全部）')}
              extra={t('Spring PathPattern, case-insensitive: /a/* matches one level, /a/** any number of levels', 'Spring PathPattern，大小写不敏感：/a/* 一级，/a/** 任意多级')}>
              <Input.TextArea autoSize={{ minRows: 3, maxRows: 10 }} placeholder="/api/issues/**" style={{ fontFamily: 'monospace' }} />
            </Form.Item>
          </Col>
          <Col span={12}>
            <Form.Item name="denyPaths" label={t('Denied paths (one per line, checked before allowed paths)', '禁止的路径（每行一条，优先于允许）')}>
              <Input.TextArea autoSize={{ minRows: 3, maxRows: 10 }} placeholder="/api/system/**" style={{ fontFamily: 'monospace' }} />
            </Form.Item>
          </Col>
        </Row>
        <Divider titlePlacement="start" plain>{t('Credentials', '凭证')}</Divider>
        <Form.Item name="stripHeaders" label={t('Remove these request headers sent by callers', '删除调用方发来的请求头')}
          extra={t('When the Mac injects the credentials, remove the callers\' own header of the same name', '凭证由 Mac 注入时，删除调用方自带的同名头')}>
          <Select mode="tags" placeholder="Authorization" />
        </Form.Item>
        <Form.List name="injectHeaders">
          {(fields, { add, remove }) => (
            <>
              <Typography.Text>{t('Injected request headers', '注入的请求头')}</Typography.Text>
              <Typography.Paragraph type="secondary" style={{ marginBottom: 8 }}>
                {t('Credential headers must be written as ', '凭证类的头必须写成 ')}
                <Typography.Text code>{t('${ENV_VAR_NAME}', '${环境变量名}')}</Typography.Text>
                {t('. Put the real value in agent.env on the Mac (restart the agent afterwards); it never appears here or in routes.yml.',
                  '，真实值放在 Mac 的 agent.env 里（改完重启 agent），这里和 routes.yml 都不会出现明文。')}
              </Typography.Paragraph>
              {fields.map((f) => (
                <Space key={f.key} align="baseline" style={{ display: 'flex' }}>
                  <Form.Item name={[f.name, 'name']} rules={[{ required: true, message: t('Header name', '头名') }]}>
                    <Input placeholder="API-Key" style={{ width: 200 }} />
                  </Form.Item>
                  <Form.Item name={[f.name, 'value']} rules={[{ required: true, message: t('Value', '值') }]}>
                    <Input placeholder="${CONTRAST_API_KEY}" style={{ width: 420, fontFamily: 'monospace' }} />
                  </Form.Item>
                  <MinusCircleOutlined onClick={() => { remove(f.name); validate() }} />
                </Space>
              ))}
              <Button type="dashed" onClick={() => add({ name: '', value: '' })} icon={<PlusOutlined />}>{t('Add header', '添加注入头')}</Button>
            </>
          )}
        </Form.List>
        <Divider titlePlacement="start" plain>{t('Other', '其他')}</Divider>
        <Row gutter={16}>
          <Col span={6}>
            <Form.Item name="responseTimeout" label={t('Upstream timeout', '上游超时')}
              extra={t('Wait for headers + max gap between data', '等响应头 + 两次收到数据的最大间隔')} rules={[required]}>
              <Input placeholder="60s" />
            </Form.Item>
          </Col>
          <Col span={6}>
            <Form.Item name="maxRequestBody" label={t('Max request body', '请求体上限')} rules={[required]}>
              <Input placeholder="1MB" />
            </Form.Item>
          </Col>
          <Col span={6}>
            <Form.Item name="maxConcurrent" label={t('Max concurrent requests', '并发上限')} rules={[required]}>
              <InputNumber min={1} max={1000} style={{ width: '100%' }} />
            </Form.Item>
          </Col>
          <Col span={6}>
            <Form.Item name="rewriteLocation" label={t('Rewrite Location', '改写 Location')} valuePropName="checked">
              <Switch />
            </Form.Item>
            <Form.Item name="rewriteBodyUrls" label={t('Rewrite URLs in JSON', '改写 JSON 里的地址')} valuePropName="checked">
              <Switch />
            </Form.Item>
          </Col>
        </Row>
      </Form>

      {validation && validation.errors.length > 0 && (
        <Alert type="error" showIcon title={t('There are errors; it cannot be saved', '有错误，不能保存')}
          description={<ul style={{ margin: 0, paddingLeft: 18 }}>{validation.errors.map((e) => <li key={e}>{e}</li>)}</ul>} style={{ marginBottom: 12 }} />
      )}
      {validation && validation.warnings.length > 0 && (
        <Alert type="warning" showIcon title={t('Warnings', '提醒')}
          description={<ul style={{ margin: 0, paddingLeft: 18 }}>{validation.warnings.map((e) => <li key={e}>{e}</li>)}</ul>} style={{ marginBottom: 12 }} />
      )}

      <Divider titlePlacement="start" plain>{t('Test with the rules above (no need to save first)', '用当前填写的规则测试（不用先保存）')}</Divider>
      <DraftTester getDraft={() => { const v = form.getFieldsValue(true) as FormValues; return { name: v.name, draft: toForm(v) } }} />

      <Modal
        open={preview !== null}
        width={820}
        title={t('Confirm save', '确认保存')}
        onCancel={() => setPreview(null)}
        onOk={save}
        okText={t('Save and apply now', '保存并立即生效')}
        cancelText={t('Cancel', '取消')}
        confirmLoading={saving}
        okButtonProps={{ disabled: !!preview && preview.validation.errors.length > 0 }}
      >
        {preview?.validation.warnings.map((w) => <Alert key={w} type="warning" title={w} style={{ marginBottom: 8 }} />)}
        <Typography.Paragraph>{t('Changes to routes.yml:', 'routes.yml 的变化：')}</Typography.Paragraph>
        {preview && <DiffView before={preview.before} after={preview.after} />}
      </Modal>
    </Drawer>
  )
}

/** 规则测试 + 连通性测试（草稿规则或已保存的路由）。 */
export function DraftTester({ getDraft, fixedRoute }: {
  getDraft?: () => { name: string; draft: RouteForm }
  fixedRoute?: string
}) {
  const { message } = App.useApp()
  const [method, setMethod] = useState('GET')
  const [path, setPath] = useState('/')
  const [decision, setDecision] = useState<{ decision: Decision; upstreamUrl: string | null } | null>(null)
  const [probe, setProbe] = useState<ProbeResult | null>(null)
  const [probing, setProbing] = useState(false)

  const body = () => (getDraft ? { ...getDraft(), method, path } : { name: fixedRoute, method, path })

  const test = async () => {
    try {
      setDecision(await post('routes/test', body()))
    } catch (e) {
      message.error(errText(e))
    }
  }

  const runProbe = async () => {
    setProbing(true)
    setProbe(null)
    try {
      setProbe(await post('routes/probe', body()))
    } catch (e) {
      message.error(errText(e))
    } finally {
      setProbing(false)
    }
  }

  return (
    <Space orientation="vertical" style={{ width: '100%' }}>
      <Space.Compact style={{ width: '100%' }}>
        <Select value={method} onChange={setMethod} style={{ width: 110 }} options={ALL_METHODS.map((m) => ({ value: m, label: m }))} />
        <Input value={path} onChange={(e) => setPath(e.target.value)} onPressEnter={test} placeholder="/api/issues/search?ps=1" style={{ fontFamily: 'monospace' }} />
        <Button onClick={test}>{t('Test rule', '测试规则')}</Button>
        <Button onClick={runProbe} loading={probing} disabled={method !== 'GET' && method !== 'HEAD'}
          title={t('Send one real request from the Mac to the platform (GET / HEAD only)', '从 Mac 实际请求一次平台（只支持 GET / HEAD）')}>
          {t('Connectivity test', '连通性测试')}
        </Button>
      </Space.Compact>
      {decision && (
        decision.decision.allowed
          ? <Alert type="success" showIcon title={t('Allowed', '放行')}
            description={<>
              {decision.decision.rule
                ? <>{t('Matched rule ', '命中规则 ')}<Mono>{decision.decision.rule}</Mono>. </>
                : t('No path restriction. ', '没有路径限制。')}
              {t('Upstream request: ', '实际请求：')}<Mono>{decision.upstreamUrl}</Mono>
            </>} />
          : <Alert type="error" showIcon title={`${t('Denied', '拒绝')} (${stageText(decision.decision.stage)})`}
            description={<>{decision.decision.reason}{decision.decision.rule && <> — {t('rule', '规则')} <Mono>{decision.decision.rule}</Mono></>}</>} />
      )}
      {probe && (
        probe.reachable
          ? <Alert type={probe.status && probe.status < 400 ? 'success' : 'warning'} showIcon
            title={t(`The platform returned ${probe.status} (${probe.ms} ms)`, `平台返回 ${probe.status}（${probe.ms} ms）`)}
            description={<>
              <div><Mono>{probe.url}</Mono></div>
              {probe.contentType && <div>Content-Type: {probe.contentType}</div>}
              {probe.location && <div>Location: <Mono>{probe.location}</Mono></div>}
              {probe.status === 401 || probe.status === 403
                ? <div>{t('The platform rejected the credentials: check the injected credentials, or the credentials the caller must send.', '平台拒绝了认证：检查注入的凭证或调用方需要自带的凭证。')}</div>
                : null}
            </>} />
          : <Alert type="error" showIcon title={t(`Cannot reach the platform (${probe.ms} ms)`, `连不上平台（${probe.ms} ms）`)}
            description={<><div><Mono>{probe.url}</Mono></div><div>{probe.error}</div>
              <div style={{ marginTop: 4, color: '#888' }}>
                {t('Common causes: DNS cannot resolve the name (wrong URL, or not on the office network); PKIX (the company root CA is not in this JDK); timeout (firewall).',
                  '常见原因：DNS 解析不到（地址写错或没在办公网）、PKIX（公司根 CA 没导入这个 JDK）、超时（防火墙）。')}
              </div></>} />
      )}
    </Space>
  )
}

function stageText(stage: string) {
  return ({
    method: t('method not allowed', '方法不允许'),
    path: t('suspicious path', '路径格式可疑'),
    deny: t('matched a deny rule', '命中禁止规则'),
    allow: t('not in the allowed paths', '不在允许列表里'),
    'method-paths': t('this method is limited to specific paths', '这个方法只能用于特定路径'),
  } as Record<string, string>)[stage] ?? stage
}
