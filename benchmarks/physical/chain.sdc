create_clock -name reference -period 1.0
set_input_delay 0.1 -clock reference [get_ports A]
set_output_delay 0.1 -clock reference [get_ports Y]
set_input_transition 0.05 [get_ports A]
set_load 0.010 [get_ports Y]
