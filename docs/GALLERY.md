[返回首页](../README.md)　/　[启动本地演示](RUNBOOK.md)

# 界面导览

以下画面来自本机模拟渠道和临时演示账号。页面上的订单、金额、渠道地址和故障记录只用于演示。点击图片可看原图。

## 登录工作台

成员和管理员使用独立密码。控制台验证会话后才展示对应数据。调用接口另用 API Key。

![登录页](assets/sign-in.png)

## 发送第一条消息

用 `learner` 进入调用台，从智谱、百炼和讯飞三款本地预设中选择一款。发送后，可展开「调用详情」查看单号、首段时间和用量。

![成员调用台](assets/playground.png)

![流式回复与结算](assets/answer.png)

## 管理密钥与接入应用

成员可以创建和停用自己的密钥。列表只展示脱敏提示，完整密钥只在创建时显示一次。站内指南支持切换模型和编程语言。

![API Key 管理](assets/keys.png)

![站内 API 指南](assets/docs.png)

## 从一条调用回到账单

在「我的调用」里，可以筛选正常结束、达到输出上限、主动停止和上游断流，查对应计费来源。调用结果和扣款状态分栏显示。

![成员调用历史](assets/history.png)

<details>
<summary>手机宽度下的调用台</summary>

<img src="assets/mobile.png" width="340" alt="移动端调用台">

</details>

## 对照上游与钱包

管理员在请求记录里看请求和尝试，在「对账与恢复」里查余额、冻结、扣款和成本。运营概览和日常调用默认排除隔离测试数据。财务核对保留原始流水。

![管理概览](assets/overview.png)

![管理员请求明细](assets/requests.png)

![管理员对账与恢复](assets/reconciliation.png)

## 配置模型与发放额度

模型和渠道独立管理。「新成员体验包」可用于验证一人一单和异步到账。

![模型与渠道](assets/models.png)

![限时额度包](assets/packs.png)
