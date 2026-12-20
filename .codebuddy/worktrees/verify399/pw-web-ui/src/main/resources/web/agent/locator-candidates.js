el => {
  const MAX_ANCESTORS = 8;
  const MAX_ATTRS = 12;
  const MAX_ANCHORS = 5;
  const MAX_RELATIONS = 6;
  const MAX_VALUE_CHARS = 200;
  const ANCHOR_ATTRS = [
    'id', 'class', 'name', 'data-testid', 'data-i18n', 'data-qa', 'data-test',
    'aria-label', 'placeholder', 'title', 'alt', 'type', 'role', 'href', 'src'
  ];
  const STATE_ATTRS = ['disabled', 'hidden', 'inert', 'aria-hidden', 'aria-expanded', 'style'];

  const short = (value) => value == null ? null : String(value).trim().slice(0, MAX_VALUE_CHARS);
  const attrsOf = (node) => {
    const out = {};
    if (!node || node.nodeType !== 1) return out;
    for (const name of ANCHOR_ATTRS) {
      if (Object.keys(out).length >= MAX_ATTRS) break;
      const value = short(node.getAttribute(name));
      if (value) out[name] = value;
    }
    return out;
  };
  const stateOf = (node) => {
    const out = {};
    if (!node || node.nodeType !== 1) return out;
    for (const name of STATE_ATTRS) {
      const value = short(node.getAttribute(name));
      if (value !== null) out[name] = value === '' ? '' : value;
    }
    return out;
  };
  const nthOfType = (node) => {
    let index = 1;
    let sibling = node.previousElementSibling;
    while (sibling) {
      if (sibling.tagName === node.tagName) index++;
      sibling = sibling.previousElementSibling;
    }
    return index;
  };
  const hasAnchor = (attrs) => Object.keys(attrs).some(key => key !== 'type' && key !== 'role');
  const descendantsOf = (node, maxDepth, maxCount, exclude) => {
    const out = [];
    const walk = (current, depth) => {
      if (out.length >= maxCount || depth > maxDepth) return;
      for (const child of Array.from(current.children || [])) {
        if (out.length >= maxCount) return;
        if (child === exclude) continue;
        const attrs = attrsOf(child);
        if (hasAnchor(attrs)) {
          out.push({
            tag: (child.tagName || '').toLowerCase(),
            attrs: attrs,
            nthOfType: nthOfType(child),
            direct: depth === 1
          });
        }
        walk(child, depth + 1);
      }
    };
    walk(node, 1);
    return out;
  };
  const factOf = (node, withAnchors, exclude) => {
    const attrs = attrsOf(node);
    return {
      tag: (node.tagName || '').toLowerCase(),
      attrs: attrs,
      state: stateOf(node),
      nthOfType: nthOfType(node),
      childAnchors: withAnchors ? descendantsOf(node, 3, MAX_ANCHORS, exclude) : []
    };
  };

  if (!el || el.nodeType !== 1) return { self: { tag: '', attrs: {}, state: {}, nthOfType: 1, childAnchors: [] }, ancestors: [], children: [], siblings: [] };
  const ancestors = [];
  let parent = el.parentElement;
  while (parent && parent.nodeType === 1 && ancestors.length < MAX_ANCESTORS) {
    ancestors.push(factOf(parent, true, el));
    parent = parent.parentElement;
  }
  const children = Array.from(el.children || []).slice(0, MAX_RELATIONS).map(c => factOf(c, false, null));
  const siblings = el.parentElement
    ? Array.from(el.parentElement.children).filter(s => s !== el).slice(0, MAX_RELATIONS).map(s => factOf(s, false, null))
    : [];
  return {
    self: factOf(el, true, null),
    ancestors: ancestors,
    children: children,
    siblings: siblings
  };
}
