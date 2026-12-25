(rows, nameSelector) => {
  const visible = el => el.getClientRects().length > 0 && getComputedStyle(el).visibility !== 'hidden';
  const clean = text => (text || '').replace(/\u200b/g, ' ').trim();
  const excluded = 'time,[role=button][aria-label*="菜单"],[aria-hidden=true],'
    + '[class*="preview" i],[class*="last-message" i],[class*="lastMessage" i],'
    + '[class*="summary" i],[class*="subtitle" i],[class*="timestamp" i],'
    + '[class*="badge" i],[class*="unread" i],[class*="avatar" i]';
  const selectors = [
    nameSelector,
    '[class*="name" i],[data-e2e="user-name"],[data-testid*="nickname" i]',
    '[class*="title" i],h3,h4,[role=heading],strong',
    '[class*="header" i] [title], [class*="header" i] [dir=auto]'
  ];
  const matched = new Set(rows);
  const wrappers = new Set();
  for (const row of rows) {
    for (let parent = row.parentElement; parent; parent = parent.parentElement) {
      if (matched.has(parent)) wrappers.add(parent);
    }
  }

  return rows.flatMap((row, index) => {
    // 同一会话的外层和内层可能同时命中，只保留最里面的行和它的原始索引。
    if (wrappers.has(row)) return [];
    const eligible = el => {
      const ignored = el.closest(excluded);
      return visible(el) && (!ignored || ignored === row || !row.contains(ignored));
    };
    const container = row.closest('.semi-list-item') || row;
    const avatar = container.querySelector('[class*="avatar" i]');
    const image = avatar?.matches('img') ? avatar :
      [...(avatar || container).querySelectorAll('img')].find(el => visible(el) && el.getAttribute('src'));
    const result = {index, avatar: image?.getAttribute('src') || '', name: '', path: '', candidate: ''};
    // 新版的昵称、徽标和时间都含 title。只读取标题栏下直接承载昵称的那一列。
    const titleParts = row.querySelectorAll(':scope > div > div[class*="title" i] > div[class*="title" i]');
    if (titleParts.length) {
      const labels = [...titleParts].filter(el => eligible(el)
        && !el.matches('[class*="tag" i],[class*="time" i],[class*="desc" i]'));
      const names = labels.map(el => clean([...el.childNodes]
        .filter(child => child.nodeType === Node.TEXT_NODE)
        .map(child => child.nodeValue).join(''))).filter(Boolean);
      if (names.length === 1) result.name = names[0];
      return [result];
    }
    for (const css of selectors) {
      const nodes = [...row.querySelectorAll(css)].filter(eligible);
      const values = new Set();
      for (const node of nodes) {
        // 昵称外层还可能含有时间、徽标，优先读实际承载昵称的子节点。
        if (nodes.some(other => other !== node && node.contains(other))) continue;
        const value = clean(node.innerText || node.getAttribute('title') || node.getAttribute('aria-label'));
        if (value && !/[\r\n]/.test(value)) values.add(value);
      }
      if (values.size === 1) {
        result.name = [...values][0];
        return [result];
      }
      if (values.size > 1) break;
    }

    // 无语义标记时只提取首个候选文本及其结构位置。是否采用由 Java 端用本地名单验证。
    const walker = document.createTreeWalker(row, NodeFilter.SHOW_TEXT);
    for (let text = walker.nextNode(); text; text = walker.nextNode()) {
      const value = clean(text.nodeValue);
      if (!value || !eligible(text.parentElement) || /^\d{1,2}:\d{2}$/.test(value)) continue;
      const path = [];
      for (let node = text; node !== row; node = node.parentElement) {
        const siblings = node.nodeType === Node.TEXT_NODE ? node.parentNode.childNodes : node.parentNode.children;
        path.push(node.nodeName + ':' + Array.prototype.indexOf.call(siblings, node));
      }
      result.path = path.reverse().join('/');
      result.candidate = value;
      break;
    }
    return [result];
  });
}
