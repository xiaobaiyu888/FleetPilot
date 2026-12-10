# FleetPilot 节点模拟器镜像（SIM-ONLY）
FROM python:3.12-alpine

WORKDIR /app
COPY node_sim.py /app/node_sim.py

ENV PYTHONUNBUFFERED=1 \
    SIM_PORT=18080 \
    SIM_NODE_COUNT=44 \
    SIM_START_INDEX=7

EXPOSE 18080

CMD ["python", "/app/node_sim.py"]
