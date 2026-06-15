# HomeWork
# 投注下注后端 (Betting Stakes Server)

一个纯 JDK 实现的 HTTP 后端，提供会话管理、客户下注、查询某个投注项目的前20高下注。
无数据库、无外部框架，使用 `com.sun.net.httpserver.HttpServer`。

## 功能

1. **获取/创建会话**
   `GET /{customerId}/session` → 返回会话密钥（字母数字，有效期10分钟）。
   同一客户在10分钟内重复调用返回相同密钥。

2. **提交下注**
   `POST /{betOfferId}/stake?sessionkey={sessionKey}`
   Body: 整数下注金额
   只有有效会话才能提交。同一个客户对同一项目可多次提交，系统只保留**最高**下注额。

3. **查询项目的前20高下注**
   `GET /{betOfferId}/highstakes`
   返回 `customerId=stake` 的CSV，按下注额降序排列。每个客户最多出现一次。
   若无下注则返回空字符串。

## 运行要求

- JDK 8 或更高版本

## 编译与运行

### 方式一：直接运行源码

```bash
javac BettingStakesServer.java
java BettingStakesServer