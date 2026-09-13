# Vosk Offline Speech Recognition Model Assets
# This directory is configured for the offline Vosk wake-word model.
# When the model files (am/final.mdl, graph/Gr.fst, etc.) are unpacked into this structure,
# Vosk loads the lightweight acoustic model to detect "Hey Echo" and "Echo" locally.
model_version=1.0
model_name=vosk-model-small-en-us
target_wake_words=hey echo, echo
