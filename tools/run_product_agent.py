import sys,threading,logging
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'ai-python'))
from waternet_ai.config import AppConfig
from waternet_ai.agent.server import AgentHttpServer
logging.basicConfig(level=logging.INFO)
server=AgentHttpServer(AppConfig.load());server.start()
try:threading.Event().wait()
except KeyboardInterrupt:server.stop()
