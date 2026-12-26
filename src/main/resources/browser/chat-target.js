(input, target) => {
  const clean = value => (value || '').replace(/\u200b/g, ' ').trim();
  const visible = node => {
    const rect = node.getBoundingClientRect();
    const style = getComputedStyle(node);
    return rect.width > 0 && rect.height > 0 && style.visibility !== 'hidden' && style.opacity !== '0';
  };
  const blocked = [
    'aside', 'nav', 'li', 'pre', '[role=list]', '[role=log]', '[role=listitem]', '[role=option]',
    '[contenteditable=true]', '[class*="item-title" i]', '[class*="itemTitle" i]',
    '[class*="conversation-item" i]', '[class*="conversationItem" i]', '[class*="session-item" i]',
    '[class*="bubble" i]', '[class*="box-item" i]', '[class*="message-item" i]',
    '[class*="messageList" i]', '[class*="message-list" i]', '[class*="history" i]',
    '[class*="preview" i]', '[class*="toolbar" i]', '[class*="suggest" i]', '[class*="quote" i]'
  ].join(',');
  const headers = 'header,[role=heading],h1,h2,h3,[data-testid=chat-title],'
    + '[class*="header" i],[class*="chat-title" i],[class*="chatTitle" i],'
    + '[class*="conversation-title" i],[class*="conversationTitle" i]';
  const nameFields = '[class*="name" i],[data-e2e*="nickname" i]';
  const titleFields = '[class*="title" i],[role=heading],h1,h2,h3';
  const box = input.getBoundingClientRect();
  const valid = el => visible(el) && !el.closest(blocked) && !el.contains(input);
  const directText = el => clean([...el.childNodes].filter(n => n.nodeType === 3).map(n => n.nodeValue).join(''));
  // 群聊标题可能把成员数拼在名称后。保留完整标题，由 Java 核对会话类型和同名冲突。
  const compare = el => {
    const text = clean(el.innerText);
    if (text === target || directText(el) === target) return 'matched';
    if (text.startsWith(target) && /^(?:\(\s*[1-9]\d{0,5}\s*人?\s*\)|（\s*[1-9]\d{0,5}\s*人?\s*）)$/.test(text.slice(target.length).trim())) {
      return 'memberCount:' + text;
    }
    return 'different';
  };

  // 只沿编辑器到会话面板的路径向上找。不能跨到同时包含左侧会话列表的公共祖先。
  let depth = 0;
  for (let branch = input; branch.parentElement; branch = branch.parentElement) {
    const panel = branch.parentElement;
    if (panel === document.body || panel.querySelector(
      'div[class*="item" i]:has(> div > div[class*="title" i] > div[class*="title" i]),'
      + '.semi-list-item-body,[class*="conversation-list" i],[class*="session-list" i]')) break;
    depth++;
    const top = panel.getBoundingClientRect().top;
    const candidates = [...panel.children].filter(el => {
      if (el === branch || !valid(el)) return false;
      const r = el.getBoundingClientRect();
      return r.top < box.top && r.bottom <= box.top + 2 && r.top - top < 100
        && r.left < box.right && r.right > box.left;
    });
    for (const section of candidates) {
      const roots = section.matches(headers) ? [section] : [...section.querySelectorAll(headers)]
        .filter(el => valid(el) && el.getBoundingClientRect().top - top < 100);
      const outer = roots.filter(el => !roots.some(other => other !== el && other.contains(el)));
      if (outer.length > 1) return 'ambiguous';
      // 无语义标签时，只接受顶部独立的非滚动标题栏，且其下方还必须有消息区。
      const root = outer[0] || section;
      if (!outer.length && (section !== candidates[0] || section.clientHeight > 120
          || section.scrollHeight > section.clientHeight + 2 || section.querySelector(blocked)
          || box.top - section.getBoundingClientRect().bottom < 80)) continue;
      if (root.getBoundingClientRect().height > 160) continue;
      for (const selector of [nameFields, titleFields]) {
        const fields = [...root.querySelectorAll(selector)].filter(el => valid(el) && clean(el.innerText));
        const leaves = fields.filter(el => !fields.some(child => child !== el && el.contains(child)));
        if (!leaves.length) continue;
        if (leaves.length !== 1) return 'ambiguous';
        return compare(leaves[0]);
      }
      const result = compare(root);
      if (result !== 'different') return result;
      const label = [...root.querySelectorAll('span,div,b,strong')].find(el => valid(el) && directText(el));
      if (label && compare(label) !== 'different') return compare(label);
      if (outer.length && clean(root.innerText)) return 'different';
    }
  }
  return 'missing:' + depth;
}
