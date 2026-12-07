FROM node:24-alpine
WORKDIR /relay
COPY --chown=node:node server.mjs .
ENV GOVORUN_HOST=0.0.0.0 GOVORUN_PORT=5078
EXPOSE 5078
USER node
CMD ["node", "server.mjs"]
