FROM node:22.16.0-alpine
WORKDIR /fixture
RUN npm install --omit=dev --no-audit --no-fund --save-exact vite@8.3.0
COPY app.mjs .
USER node
ENTRYPOINT ["node", "/fixture/app.mjs"]
