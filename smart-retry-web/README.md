# Smart Retry 管理系统

## 项目简介

Smart Retry 管理系统是一个基于 Spring Boot + Vue3 的重试任务管理平台，提供实例监控、任务管理等核心功能。

## 技术栈

### 后端
- Spring Boot 3.3.5
- Spring Security（HTTP Basic，默认启用）
- MyBatis
- MySQL（当前管理端 Mapper 与默认配置）
- Maven

### 前端
- Vue 3
- Element Plus
- ECharts
- Vite

## 功能模块

### 1. 整体分布（Dashboard）
- 活跃实例数量监控
- 分片分布情况
- 实例心跳延迟监控
- 任务状态分布（饼图）
- 各任务类型积压量
- 终态死信分布（近24小时，按最后状态更新时间近似）
- 任务处理速率
- 任务平均耗时

### 2. 实例管理
- 实例列表查询（支持分页）
- 按创建者ID、实例ID模糊查询
- 编辑实例（仅未分配分片可修改instanceId，必须为合法IPv4地址，端口范围1到65535；同一实例ID不能绑定多个分片）
- 删除实例（存在待执行、执行中，或失败但仍有剩余重试次数的任务时禁止删除）

### 3. 任务管理
- 任务列表查询（支持分页；任务编码、状态精确查询，任务描述模糊查询）
- 创建任务（必填：taskCode, taskDesc, retryNum, delaySecond, intervalSecond, param, shardingKey；分片必须存在且已绑定有效实例，插入SQL会原子复核分片；可选 uniqueKey 用于活动任务去重，空白值按NULL处理，不参与去重）
- 编辑任务（执行中的任务不能编辑；待执行任务必须保留至少一次重试次数；调整 retryNum 时同步平移 originRetryNum，保持已消耗次数与动态退避进度不变）
- 删除任务（执行中的任务不能删除）
- 批量删除任务
- 参数JSON格式校验

## 快速开始

### 环境要求
- JDK 17+
- Node.js 22.13+
- pnpm 11.25.0
- Maven 3.6+
- MySQL 5.7+

### 数据库初始化

执行项目根目录 `doc/smart_retry_mysql.sql` 初始化数据库。

### 后端启动

1. 通过环境变量配置数据库。数据库地址和用户名有本地开发默认值，密码必须显式提供；不要将真实密码写入 `application.yml`、脚本或命令历史。
   ```yaml
   spring:
     datasource:
       url: ${SMART_RETRY_WEB_DATASOURCE_URL:jdbc:mysql://localhost:3306/retry_task?useUnicode=true&characterEncoding=utf8&useSSL=false&serverTimezone=Asia/Shanghai}
       username: ${SMART_RETRY_WEB_DATASOURCE_USERNAME:root}
       password: ${SMART_RETRY_WEB_DATASOURCE_PASSWORD:}
   ```

   启动前至少设置 `SMART_RETRY_WEB_DATASOURCE_PASSWORD`；使用其他数据库或账号时同时设置 `SMART_RETRY_WEB_DATASOURCE_URL`、`SMART_RETRY_WEB_DATASOURCE_USERNAME`。

2. 编译打包
   ```bash
   cd smart-retry-web
   mvn clean package
   ```

3. 运行
   ```bash
   # 必须通过环境变量提供密码；不要将真实密码写入 application.yml、脚本或命令历史。
   export SMART_RETRY_WEB_SECURITY_USERNAME='admin'
   export SMART_RETRY_WEB_SECURITY_PASSWORD='<由密码管理器生成的独立强密码>'
   java -jar target/smart-retry-web-1.0.4.jar
   ```

   或在IDE中直接运行 `com.smart.retry.Main` 类

4. 访问 http://localhost:8076
   浏览器访问同源页面后，首次调用 `/api/**` 时会要求输入上述 HTTP Basic 用户名和密码。

### 认证、监听地址与 CORS

- `smart.retry.web.security.enabled` 默认为 `true`，对应环境变量 `SMART_RETRY_WEB_SECURITY_ENABLED`。`/api/**` 全部需要认证；静态页面、脚本和样式可以加载，但不代表 API 可以匿名调用。认证使用 Spring Security 的无状态 HTTP Basic，不签发或持久化自造 token。
- 用户名和密码分别通过 `SMART_RETRY_WEB_SECURITY_USERNAME`、`SMART_RETRY_WEB_SECURITY_PASSWORD` 配置。默认用户名为 `admin`，**没有默认密码**；启用认证但未提供密码时应用拒绝启动。生产环境应使用密码管理器生成独立强密码，并通过 HTTPS 或同主机反向代理传输，避免 Basic 凭据以明文 HTTP 暴露。
- `server.address` 默认为 `127.0.0.1`，可通过 `SMART_RETRY_WEB_SERVER_ADDRESS` 覆盖。绑定 `0.0.0.0`、局域网地址或其他非回环地址时，必须启用认证，密码至少 16 个字符且包含大小写字母、数字、符号四类中的至少三类；默认弱密码、与用户名相同的密码均拒绝启动。不能只依赖防火墙而关闭管理 API 认证。
- `SMART_RETRY_WEB_SECURITY_ENABLED=false` 仅用于明确的本地开发，且只允许回环监听地址；非回环监听时应用拒绝启动。关闭后启动日志会输出醒目警告。生产同源部署仍应开启认证。
- CORS 默认仅允许 `http://localhost:3000`、`http://127.0.0.1:3000`，可用逗号分隔的 `SMART_RETRY_WEB_CORS_ALLOWED_ORIGINS` 设置精确白名单。配置只允许 HTTP(S) origin，不允许路径、用户信息、`null` 或 `*`；不会返回任意 `Origin`，也不存在通配符与 `allowCredentials=true` 的组合。

### 前端开发模式

1. 安装依赖
   ```bash
   cd smart-retry-web/src/main/resources/smart-retry-ui
   pnpm install --frozen-lockfile
   ```

2. 启动开发服务器
   ```bash
   pnpm dev
   ```

3. 访问 http://localhost:3000

### 前端生产构建

1. 构建前端
   ```bash
   cd smart-retry-web/src/main/resources/smart-retry-ui
   pnpm build
   ```

2. 构建后的文件会自动输出到 `smart-retry-web/src/main/resources/static` 目录

3. 重新启动后端应用即可访问

## API接口说明

### 仪表盘接口
- `GET /api/dashboard/data` - 获取仪表盘监控数据

### 实例管理接口
- `POST /api/instance/query` - 分页查询实例列表
- `PUT /api/instance/update` - 更新实例信息
- `DELETE /api/instance/delete/{id}` - 删除实例

### 任务管理接口
- `POST /api/task/query` - 分页查询任务列表
- `POST /api/task/create` - 创建任务
- `PUT /api/task/update` - 更新任务
- `DELETE /api/task/delete/{id}` - 删除任务
- `DELETE /api/task/batch-delete` - 批量删除任务
- `GET /api/task/sharding-options` - 获取分片选择列表

### 错误状态约定

- `401`：缺少 HTTP Basic 凭据、用户名或密码错误
- `403`：跨域请求来源不在精确白名单中
- `400`：参数校验失败、非法状态、非法JSON或时间参数非法
- `404`：任务或实例不存在
- `409`：活动任务唯一键冲突、分片不存在或未绑定有效实例、实例ID已绑定其他分片、运行中任务编辑或删除、任务状态已被并发修改、实例存在活动任务时删除
- `500`：未分类内部异常，响应只返回固定错误信息

## 项目结构

```
smart-retry-web/
├── src/main/java/com/smart/retry/
│   ├── Main.java                          # 启动类
│   └── web/
│       ├── config/                        # 配置类
│       │   └── WebConfig.java
│       ├── controller/                    # 控制器层
│       │   ├── DashboardController.java
│       │   ├── InstanceController.java
│       │   └── TaskController.java
│       ├── service/                       # 服务层
│       │   ├── DashboardService.java
│       │   ├── InstanceService.java
│       │   └── TaskService.java
│       └── dto/                           # 数据传输对象
│           ├── Result.java
│           ├── PageRequest.java
│           ├── PageResult.java
│           ├── dashboard/                 # 仪表盘相关DTO
│           ├── instance/                  # 实例相关DTO
│           └── task/                      # 任务相关DTO
├── src/main/resources/
│   ├── application.yml                    # 应用配置
│   ├── static/                            # 前端静态资源（构建后）
│   └── smart-retry-ui/                    # 前端源码
│       ├── src/
│       │   ├── api/                       # API接口
│       │   ├── layout/                    # 布局组件
│       │   ├── router/                    # 路由配置
│       │   ├── utils/                     # 工具类
│       │   ├── views/                     # 页面组件
│       │   ├── App.vue
│       │   └── main.js
│       ├── index.html
│       ├── package.json
│       └── vite.config.js
└── pom.xml
```

## 注意事项

1. **数据库配置**：当前管理端只提供 `mapper/mysql` 的 MyBatis Mapper，默认使用 MySQL；不能仅替换 PostgreSQL/Oracle 数据源，须先提供并验证对应数据库的 Mapper。

2. **实例ID格式**：instanceId必须是合法IPv4地址加端口，端口范围为 `1..65535`，例如：`192.168.1.100:8080`

3. **任务参数**：param字段必须是有效的JSON格式，前端会进行校验

4. **分页与删除限制**：
   - pageNum 为 `1..1000000`，pageSize 为 `1..100`，显式 null 或越界返回400
   - 执行中的任务不能删除，前端也会禁用其选择、编辑和删除按钮
   - 删除实例采用预检与单条SQL `NOT EXISTS` 原子守卫，阻止预检后新增活动任务的竞态；终态历史任务保留

5. **编辑限制**：
   - 执行中的任务不能编辑，待执行任务不能改成零重试次数
   - 调整 retryNum 时同步调整 originRetryNum，保持 `originRetryNum - retryNum`（已消耗次数）不变，避免动态退避跳变
   - 实例只能编辑未分配分片的instanceId字段，活跃分片禁止修改归属
   - 任务可修改nextPlanTime、retryNum、param，并可按状态机规则调整status；编辑不可变更shardingKey，前端不提供该控件

6. **调度失败处理**：
   - 任务下次执行时间因参数非法或数值溢出无法计算时，调度器会将任务原子停用为 `FAIL`、`retryNum=0`
   - 停用时清理活动去重键并记录失败原因，避免任务继续占用去重名额或按旧计划时间反复入队
   - 该行为使用任务状态和剩余重试次数作为 CAS 守卫，任务已被并发修改时不会覆盖新状态

7. **死信检测边界**：
   - `dead-task.task-max-execute-timeout` 必须大于 0，否则应用配置绑定失败
   - 超时死信复活时会把 `nextPlanTime` 刷新为数据库当前时间，避免任务沿用旧计划时间立即重入队
   - 死信复活是至少一次语义，无法取消仍在业务代码中执行的旧调用，业务处理器仍需保证幂等
   - 仪表盘的终态死信分布仅统计当前 `status=FAIL` 且 `retry_num=0` 的任务，按 `gmt_modified` 所在小时分桶；该时间是最后状态更新时间的近似值，不是失败事件时间，后续更新会改变时间桶
   - 任务恢复待执行、改为成功或删除后不再计入终态死信；该分布不是失败事件历史，也不表示历史失败次数

8. **数据库测试边界**：Web 数据库测试使用 H2 MySQL 兼容模式，只证明SQL映射与事务语义，不等于真实MySQL、PostgreSQL或Oracle已通过验证。

## 监控指标说明

### 告警建议
- **任务积压增长过快**：某任务类型待执行数量每分钟增长 > 100，等级P1
- **终态死信任务积压**：建议按当前 `FAIL` 且 `retry_num=0` 的任务存量设告警；如需按真实失败事件时间告警，必须另行持久化状态事件，不能直接使用 `gmt_modified`
- **分片负载不均**：某实例持有分片数 > 平均分片数 * 2，等级P2

## 常见问题

### 1. 前端跨域问题
开发模式下，Vite已配置代理转发API请求到后端。生产模式下，前端打包后由后端提供，不存在跨域问题。

### 2. 数据库连接失败
检查 `application.yml` 中的数据库配置是否正确，确保数据库服务已启动。

### 3. MyBatis Mapper找不到
确保 `application.yml` 中的 `mybatis.mapper-locations` 配置正确指向对应的XML文件。

## 开发者

Smart Retry Team

## 许可证

MIT License
