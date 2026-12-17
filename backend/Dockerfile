FROM node:22-slim
WORKDIR /app
COPY package.json ./
COPY index.js ./
COPY src ./src
ENV PORT=8080
EXPOSE 8080
CMD ["node", "src/server.mjs"]
