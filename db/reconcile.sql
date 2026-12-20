-- 找出已结算却缺少账单、金额不同、状态不匹配或差额流水丢失的请求。
SELECT h.user_id, h.request_id, h.status, h.charged, b.cost, h.overage, q.amount
FROM t_balance_hold h
LEFT JOIN t_billing_record b ON b.request_id=h.request_id
LEFT JOIN t_quota_ledger q ON q.request_id=h.request_id
WHERE (h.status='settled' AND (b.request_id IS NULL OR h.charged<>b.cost))
   OR (h.status<>'settled' AND b.request_id IS NOT NULL)
   OR h.overage<>COALESCE(q.amount,0);

-- 找出冻结总额超过账面余额的账户。
SELECT a.user_id, a.balance, SUM(h.amount) AS frozen
FROM t_billing_account a JOIN t_balance_hold h ON h.user_id=a.user_id
WHERE h.status='open'
GROUP BY a.user_id, a.balance
HAVING SUM(h.amount)>a.balance;

-- 本实验库只处理单币种，账户的累计消费从零开始。
SELECT a.user_id, a.total_spent, COALESCE(SUM(b.cost),0) AS billed
FROM t_billing_account a LEFT JOIN t_billing_record b ON b.user_id=a.user_id
GROUP BY a.user_id,a.total_spent
HAVING a.total_spent<>COALESCE(SUM(b.cost),0);

SELECT consumed, (SELECT COALESCE(SUM(cost_basis),0) FROM t_billing_record) AS basis
FROM t_pool_account WHERE id=1
AND consumed<>(SELECT COALESCE(SUM(cost_basis),0) FROM t_billing_record);
