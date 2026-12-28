FROM node:24-alpine AS build
WORKDIR /panel
COPY package*.json ./
RUN npm ci
COPY . .
RUN npm run build && npm prune --omit=dev

FROM node:24-alpine
WORKDIR /panel
COPY --from=build /panel/dist dist
COPY --from=build /panel/node_modules node_modules
COPY package.json .
CMD ["node", "dist/server/index.js"]
