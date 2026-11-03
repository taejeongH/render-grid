FROM node:24-bookworm-slim
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci
COPY . .
# 소스는 호스트에서 읽고 Linux 의존성은 별도 볼륨에 보관한다.
CMD ["sh", "-c", "npm ci && exec npm run dev -- --host 0.0.0.0"]
