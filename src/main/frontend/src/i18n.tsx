import { createContext, useContext } from 'react'
import { Segmented } from 'antd'

// 界面语言：英文 / 中文。默认跟随浏览器（中文浏览器显示中文，其他显示英文），用户切换后记住。
// 用法：t('English text', '中文文字')。后端的错误和校验提示按请求头 Accept-Language 返回对应语言。

export type Lang = 'en' | 'zh'

const KEY = 'relay-admin-lang'

function detect(): Lang {
  try {
    const saved = localStorage.getItem(KEY)
    if (saved === 'en' || saved === 'zh') return saved
  } catch {
    // ignore
  }
  return (navigator.language ?? '').toLowerCase().startsWith('zh') ? 'zh' : 'en'
}

let current: Lang = detect()

export function getLang(): Lang {
  return current
}

export function storeLang(l: Lang) {
  current = l
  try {
    localStorage.setItem(KEY, l)
  } catch {
    // ignore
  }
}

export function t(en: string, zh: string): string {
  return current === 'zh' ? zh : en
}

export const LangContext = createContext<{ lang: Lang; setLang: (l: Lang) => void }>({
  lang: current,
  setLang: () => {},
})

export function LangSwitch() {
  const { lang, setLang } = useContext(LangContext)
  return (
    <Segmented
      size="small"
      value={lang}
      onChange={(v) => setLang(v as Lang)}
      options={[
        { label: 'EN', value: 'en' },
        { label: '中文', value: 'zh' },
      ]}
    />
  )
}
