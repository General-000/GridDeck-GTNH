// Zero-dependency Chinese Pinyin initials extractor using Intl.Collator('zh-CN')
const BOUNDARIES: Array<[string, string]> = [
  ['a', '阿'], ['b', '芭'], ['c', '擦'], ['d', '搭'], ['e', '蛾'],
  ['f', '发'], ['g', '噶'], ['h', '哈'], ['j', '击'], ['k', '喀'],
  ['l', '垃'], ['m', '妈'], ['n', '拿'], ['o', '哦'], ['p', '啪'],
  ['q', '期'], ['r', '然'], ['s', '撒'], ['t', '塌'], ['w', '挖'],
  ['x', '昔'], ['y', '压'], ['z', '匝']
];

const OVERRIDES: Record<string, string> = {
  '钻': 'z', '铁': 't', '金': 'j', '铜': 't', '锡': 'x', '铝': 'l', '钢': 'g',
  '钛': 't', '钨': 'w', '铂': 'b', '铱': 'y', '锇': 'e', '铬': 'g', '镍': 'n',
  '铅': 'q', '银': 'y', '铀': 'y', '钚': 'b', '硅': 'g', '锂': 'l', '钠': 'n',
  '钾': 'j', '镁': 'm', '钙': 'g', '氯': 'l', '氟': 'f', '硫': 'l', '磷': 'l',
  '碳': 't', '氢': 'q', '氧': 'y', '氮': 'd', '氦': 'h', '氖': 'n', '氩': 'y',
  '氪': 'k', '氙': 'x', '氡': 'd', '汞': 'g', '砷': 's', '铋': 'b', '锑': 't',
  '钴': 'g', '锰': 'm', '锌': 'x', '镉': 'g', '钼': 'm', '铌': 'n', '钽': 't',
  '锆': 'g', '铪': 'h', '钒': 'f', '铼': 'l', '钌': 'l', '铑': 'l', '钯': 'b',
  '铟': 'y', '镓': 'j', '锗': 'z', '铯': 's', '铷': 'r', '锶': 's', '钡': 'b',
  '铍': 'p', '硼': 'p', '钇': 'y', '镧': 'l', '铈': 's', '钕': 'n', '钐': 's',
  '铕': 'y', '钆': 'g', '铽': 't', '镝': 'd', '钬': 'h', '铒': 'e', '铥': 'd',
  '镱': 'y', '镥': 'l', '钍': 't', '镅': 'm', '锔': 'j', '锎': 'k', '中': 'z',
  '黏': 'n', '砾': 'l', '熔': 'r', '锭': 'd', '板': 'b', '杆': 'g', '箔': 'b',
  '环': 'h', '壳': 'k', '槽': 'c', '泵': 'b', '阀': 'f', '缸': 'g', '芯': 'x',
  '晶': 'j', '矿': 'k', '粉': 'f', '粒': 'l', '液': 'y', '气': 'q',
  '酸': 's', '碱': 'j', '盐': 'y', '烃': 't', '烯': 'x', '烷': 'w', '醇': 'c',
  '醚': 'm', '酮': 't', '酯': 'z', '苯': 'b', '酚': 'f', '胺': 'a', '硝': 'x',
  '氨': 'a', '氰': 'q', '碘': 'd', '溴': 'x'
};

const collator = new Intl.Collator('zh-CN');
const cache = new Map<string, string>();

function charInitial(ch: string): string {
  if (OVERRIDES[ch]) return OVERRIDES[ch];
  const code = ch.charCodeAt(0);
  if (code < 128) return ch.toLowerCase();
  if (code < 0x4e00 || code > 0x9fff) return '';
  let letter = '';
  for (let i = BOUNDARIES.length - 1; i >= 0; i--) {
    if (collator.compare(ch, BOUNDARIES[i][1]) >= 0) {
      letter = BOUNDARIES[i][0];
      break;
    }
  }
  return letter;
}

export function toPinyinInitials(str: string): string {
  if (!str) return '';
  const hit = cache.get(str);
  if (hit !== undefined) return hit;
  let out = '';
  for (let i = 0; i < str.length; i++) {
    out += charInitial(str[i]);
  }
  if (cache.size > 4000) cache.clear();
  cache.set(str, out);
  return out;
}

export function matchesSearch(query: string, ...fields: Array<string | undefined>): boolean {
  const q = (query || '').trim().toLowerCase();
  if (!q) return true;
  const tokens = q.split(/\s+/).filter(Boolean);
  for (const tok of tokens) {
    let matched = false;
    for (const f of fields) {
      if (!f) continue;
      const lower = f.toLowerCase();
      if (lower.includes(tok)) {
        matched = true;
        break;
      }
      if (/^[a-z0-9_-]+$/.test(tok)) {
        if (toPinyinInitials(f).includes(tok)) {
          matched = true;
          break;
        }
      }
    }
    if (!matched) return false;
  }
  return true;
}
