async page => {
  const results = {};
  const failures = [];

  function record(name, actual, expected) {
    results[name] = actual;
    if (expected !== null && actual !== expected) {
      failures.push(name + ': expected ' + expected + ', got ' + actual);
    }
  }

  async function count(locator, name, expected) {
    record(name, await locator.count(), expected === undefined ? null : expected);
    return locator;
  }

  async function click(locator) {
    await locator.first().click();
  }

  await page.reload();
  await count(page.locator('[data-testid="overlay-base"]').getByRole('button', { name: '提交', exact: true }), 'baseSubmitScoped', 1);
  await count(page.getByRole('button', { name: '提交', exact: true }), 'submitBeforeOverlay', 1);

  await click(page.locator('[data-testid="open-overlay-1"]'));
  // 第一层 overlay 会覆盖第二层触发按钮；这是测试环境操作，不代表被测元素定位。
  await page.evaluate(() => toggleOverlay('overlay-2', true));
  await count(page.getByRole('button', { name: '提交', exact: true }), 'submitWithTwoOverlays', 3);
  const topOverlay = await count(page.locator('[data-testid="overlay-2-panel"]').getByRole('button', { name: '提交', exact: true }), 'topOverlaySubmitScoped', 1);
  await click(topOverlay);
  record('overlayClickLog', await page.locator('[data-testid="stress-log"]').textContent(), null);
  await page.evaluate(() => closeOverlays());

  await click(page.locator('[data-testid="open-portal"]'));
  await count(page.getByRole('button', { name: '提交', exact: true }), 'submitWithPortal', 2);
  const portalAction = await count(page.locator('[data-testid="portal-panel"]').getByRole('button', { name: '提交', exact: true }), 'portalSubmitScoped', 1);
  await click(portalAction);
  await click(page.locator('[data-testid="open-portal"]'));

  await click(page.locator('[data-testid="open-native-dialog"]'));
  await count(page.locator('#native-dialog').getByRole('button', { name: '确认', exact: true }), 'nativeDialogConfirmScoped', 1);
  await page.locator('#native-dialog button', { hasText: '关闭' }).click();

  await click(page.locator('[data-testid="open-popover"]'));
  await count(page.locator('[data-testid="popover-panel"]').getByRole('button', { name: '确认', exact: true }), 'popoverConfirmScoped', 1);
  await page.evaluate(() => document.getElementById('action-popover').hidePopover());

  await count(page.locator('.hidden-variant'), 'hiddenVariantAll', 8);
  await count(page.locator('[data-testid="hidden-visible-target"] .hidden-variant'), 'hiddenVariantVisibleTarget', 1);
  record('hiddenVariantVisible', await page.locator('.hidden-variant:visible').count(), null);

  await count(page.locator('#shared-id'), 'duplicateIdGroup', 2);
  await count(page.locator('[data-testid="identity-zone-a"] #shared-id'), 'duplicateIdScopedA', 1);
  await count(page.locator('[data-testid="identity-zone-b"] #shared-id'), 'duplicateIdScopedB', 1);

  const frame = page.frameLocator('#frame-level-1');
  await count(frame.getByRole('button', { name: '保存', exact: true }), 'frameSave', 1);
  await count(frame.frameLocator('#frame-level-2').getByRole('button', { name: '保存', exact: true }), 'nestedFrameSave', 1);
  await count(page.locator('[data-testid="nested-shadow-save"]'), 'nestedShadowSave', 1);

  await count(page.locator('[data-testid="task-item"]'), 'taskGroupInitial', 4);
  await click(page.locator('[data-testid="shuffle-tasks"]'));
  await count(page.locator('[data-testid="task-item"]'), 'taskGroupAfterShuffle', 4);
  await count(page.locator('[data-testid="task-action"]'), 'taskActionGroupAfterShuffle', 4);
  await click(page.locator('[data-testid="add-task"]'));
  await count(page.locator('[data-testid="task-item"]'), 'taskGroupAfterAdd', 5);
  await click(page.locator('[data-testid="remove-task"]'));
  await count(page.locator('[data-testid="task-item"]'), 'taskGroupAfterRemove', 4);

  await count(page.getByRole('button', { name: 'SVG 操作', exact: true }), 'svgRoleAction', 1);
  await count(page.getByRole('button', { name: '自定义操作', exact: true }), 'customElementRoleAction', 1);
  await count(page.locator('[data-testid="unicode-action"]'), 'unicodeActionScoped', 1);
  await count(page.locator('[data-testid="newline-attr"]'), 'newlineAttrScoped', 1);

  return { passed: failures.length === 0, failures, results };
}
